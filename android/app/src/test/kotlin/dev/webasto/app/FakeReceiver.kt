package dev.webasto.app

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement
import java.util.zip.CRC32
import kotlinx.coroutines.yield
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import webasto.protocol.Keyx
import webasto.protocol.Proto
import webasto.protocol.Role
import webasto.protocol.Session
import webasto.protocol.Transport

// A receiver (or sender) at the other end of a GattTransport. It speaks the handshake of docs/ble.md with its own
// HMAC code and seals with the protocol module's Session in the server directions. Everything is delivered inline,
// so a test steps through the exchange on one thread.
class FakeReceiver(
    private val key: ByteArray,
    val role: Int = Role.RECEIVER,
    var fw: String = "2.15.0",
    var profile: Int = 2,
    var hasHistory: Boolean = role == Role.RECEIVER,
    var hasLog: Boolean = role == Role.RECEIVER,
    var hasAuth: Boolean = true,
    var hasBulk: Boolean = true,
) : GattTransport {
    override var listener: GattTransport.Listener? = null

    @Volatile var connects = 0
    @Volatile var disconnects = 0
    @Volatile var connected = false
    @Volatile var connectFailures = 0
    var rejectProof = false
    // The light's setup window without a code: takes [6][client key], then authenticates with the Kp of the exchange.
    var pairingOpen = false
    private var pairingKey: ByteArray? = null
    var silentAuth = false

    // Plain command frames [op][id][args] as received, and the subscriptions.
    val received = mutableListOf<ByteArray>()
    val subscribed = mutableSetOf<String>()
    val subscribeOrder = mutableListOf<String>()

    // Ops that get no answer at all.
    val silentOps = mutableSetOf<Int>()

    // Takes an op first; true means the test answers it itself (with result(), notify...).
    var handler: ((op: Int, id: Int, args: ByteArray) -> Boolean)? = null

    // Frames for a history download of the given command; default is a small clean one.
    var historyFrames: (id: Int) -> List<ByteArray> = { id -> TestFrames.history(id, 40, 15) }
    var tripFrames: (id: Int) -> List<ByteArray> = { _ -> TestFrames.trips(3) }
    var statusBytes: () -> ByteArray = { TestFrames.status(odometerKm = 123_456) }

    private var server: Session? = null
    private var cn = ByteArray(0)
    private var sn = ByteArray(16)
    private val random = SecureRandom()

    // ---- GattTransport ----

    override suspend fun connect() {
        connects++
        if (connectFailures > 0) {
            connectFailures--
            throw LinkException("Verbindung abgelehnt")
        }
        connected = true
        server = null
        pairingKey = null
        negotiatedMtu = if (mtuRequest > 23) minOf(mtuRequest, grantedMtu) else 23
    }

    override fun hasCharacteristic(uuid: String): Boolean = when (uuid) {
        Proto.AUTH_UUID -> hasAuth
        Proto.HISTORY_UUID -> hasHistory
        Proto.LOG_UUID -> hasLog
        Proto.BULK_UUID -> hasBulk
        Proto.INFO_UUID, Proto.STATUS_UUID, Proto.COMMAND_UUID, Proto.RESULT_UUID -> true
        else -> false
    }

    override suspend fun read(uuid: String): ByteArray = byteArrayOf(profile.toByte())

    override suspend fun subscribe(uuid: String) {
        subscribed.add(uuid)
        subscribeOrder.add(uuid)
        if (uuid == Proto.STATUS_UUID) notifySealed(Proto.CHR_STATUS, Proto.STATUS_UUID, statusBytes())
    }

    override suspend fun unsubscribe(uuid: String) { subscribed.remove(uuid) }

    override suspend fun disconnect() {
        if (connected) disconnects++
        connected = false
    }

    override suspend fun write(uuid: String, bytes: ByteArray) {
        check(connected) { "not connected" }
        when (uuid) {
            Proto.AUTH_UUID -> auth(bytes)
            Proto.COMMAND_UUID -> command(bytes)
            else -> error("write to $uuid")
        }
    }

    // ---- bulk transfer (the device end of the spec) ----

    // The MTU the stack grants a request, what connect() asked for, and the result.
    var grantedMtu = 517
    val mtuRequests = mutableListOf<Int>()
    private var mtuRequest = 0
    private var negotiatedMtu = 23
    override val mtu: Int get() = negotiatedMtu

    override fun requestMtuOnConnect(mtu: Int) {
        mtuRequests.add(mtu)
        mtuRequest = mtu
    }

    val priorities = mutableListOf<Boolean>()

    override suspend fun setHighPriority(high: Boolean) { priorities.add(high) }

    // Result code of FAILED for a TEST command (null: accept it), arrival numbers of frames that get lost, a wrong CRC
    // in the ACKs, a device that takes no frames, and a hook after every accepted frame.
    var bulkRefuse: Int? = null
    var bulkDrop = emptySet<Int>()
    var bulkBadCrc = false
    var bulkDeaf = false
    var onBulkFrame: (FakeReceiver) -> Unit = {}
    val bulkData = java.io.ByteArrayOutputStream()
    var bulkOpen: Boolean = false
        private set
    val bulkWrites = mutableListOf<Int>()
    private var bulk: BulkDev? = null

    // The OTA end of the spec (subs 2 and 3): the zlib stream is inflated when the last wire byte is in, the hash is
    // checked at OtaFinish, then the unit "restarts" with otaNewFw (the link drops, the next connect shows the new version).
    var otaRestart = true
    var otaNewFw = "2.99.0"
    var otaInstalled: ByteArray? = null
        private set
    var otaStarts = 0
        private set
    var otaFinishes = 0
        private set
    var aborts = 0
        private set
    private var otaReady: ByteArray? = null
    private var otaSha: ByteArray? = null

    private class BulkDev(val id: Int, val total: Long, val window: Int, val ota: Ota? = null) {
        class Ota(val flags: Int, val image: Long)
        val crc = CRC32()
        var expected = 0L
        var sinceAck = 0
        var lastNak = -1L
        var arrivals = 0
    }

    override suspend fun writeNoResponse(uuid: String, bytes: ByteArray) {
        check(connected) { "not connected" }
        check(uuid == Proto.BULK_UUID) { "write to $uuid" }
        yield()
        bulkFrame(bytes)
    }

    private fun u32(x: Long) = ByteArray(4) { (x ushr (8 * it)).toByte() }

    private fun bulkFrame(f: ByteArray) {
        val b = bulk ?: return
        if (bulkDeaf) return
        bulkWrites.add(f.size)
        if (b.arrivals++ in bulkDrop) return
        val offset = (0 until 4).sumOf { (f[it].toLong() and 0xFF) shl (8 * it) }
        if (offset != b.expected) {
            if (b.lastNak != b.expected) {
                b.lastNak = b.expected
                notifyRaw(Proto.BULK_UUID, byteArrayOf(2) + u32(b.expected))
            }
            return
        }
        val n = f.size - 4
        bulkData.write(f, 4, n)
        b.crc.update(f, 4, n)
        b.expected += n
        b.sinceAck += n
        if (b.sinceAck >= b.window / 2 || b.expected == b.total) {
            b.sinceAck = 0
            notifyRaw(Proto.BULK_UUID, byteArrayOf(1) + u32(b.expected) + u32(if (bulkBadCrc) b.crc.value xor 1 else b.crc.value))
        }
        if (b.expected == b.total) {
            val ota = b.ota
            if (ota != null) {
                val img = inflate(bulkData.toByteArray(), ota)
                bulk = null
                if (img == null) {
                    bulkOpen = false
                    result(b.id, 4, 4)
                    return
                }
                otaReady = img
            } else {
                bulk = null
                bulkOpen = false
            }
            notifyRaw(Proto.BULK_UUID, byteArrayOf(3) + u32(b.total) + u32(1234) + u32(56))
            result(b.id, 3, 1)
        }
        onBulkFrame(this)
    }

    // null when the stream is no valid zlib stream or does not give exactly the announced size.
    private fun inflate(wire: ByteArray, ota: BulkDev.Ota): ByteArray? {
        if (ota.flags and 1 == 0) return wire.takeIf { it.size.toLong() == ota.image }
        val inf = java.util.zip.Inflater()
        return try {
            inf.setInput(wire)
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) return null
                out.write(buf, 0, n)
                if (out.size() > ota.image) return null
            }
            out.toByteArray().takeIf { it.size.toLong() == ota.image }
        } catch (e: java.util.zip.DataFormatException) {
            null
        } finally {
            inf.end()
        }
    }

    private fun otaStart(id: Int, args: ByteArray) {
        val refuse = bulkRefuse
        if (refuse != null) return result(id, 4, refuse)
        val roleByte = args[1].toInt() and 0xFF
        val flags = args[2].toInt() and 0xFF
        fun u32At(o: Int) = (0 until 4).sumOf { (args[o + it].toLong() and 0xFF) shl (8 * it) }
        val wire = u32At(3)
        val image = u32At(7)
        val expectedRole = if (role == Role.RECEIVER) 1 else 2
        if (roleByte != expectedRole || flags and 1.inv() != 0 || wire == 0L || image == 0L || args.size != 1 + 1 + 1 + 4 + 4 + 32 + 2) {
            return result(id, 4, 4)
        }
        otaSha = args.copyOfRange(11, 43)
        val window = (args[43].toInt() and 0xFF) or ((args[44].toInt() and 0xFF) shl 8)
        otaStarts++
        otaReady = null
        bulkData.reset()
        bulk = BulkDev(id, wire, window, BulkDev.Ota(flags, image))
        bulkOpen = true
        result(id, 0)
    }

    private fun otaFinish(id: Int) {
        val img = otaReady
        val sha = otaSha
        otaFinishes++
        if (img == null || sha == null) return result(id, 4, 5)
        otaReady = null
        bulkOpen = false
        if (!java.security.MessageDigest.getInstance("SHA-256").digest(img).contentEquals(sha)) return result(id, 4, 4)
        otaInstalled = img
        result(id, 0)
        result(id, 3, 1)
        if (otaRestart) {
            fw = otaNewFw
            dropLink("Neustart")
        }
    }

    private fun bulkCommand(id: Int, args: ByteArray) {
        when (args.firstOrNull()?.toInt()) {
            0 -> {
                aborts++
                bulk = null
                bulkOpen = false
                otaReady = null
                result(id, 3, 1)
            }
            2 -> otaStart(id, args)
            3 -> otaFinish(id)
            1 -> {
                val refuse = bulkRefuse
                if (refuse != null) {
                    result(id, 4, refuse)
                    return
                }
                bulkData.reset()
                val total = (0 until 4).sumOf { (args[2 + it].toLong() and 0xFF) shl (8 * it) }
                val window = (args[6].toInt() and 0xFF) or ((args[7].toInt() and 0xFF) shl 8)
                bulk = BulkDev(id, total, window)
                bulkOpen = true
                result(id, 0)
            }
            else -> result(id, 4, 4)
        }
    }

    // ---- simulation controls ----

    fun dropLink(reason: String = "Verbindung getrennt (Status 8)") {
        connected = false
        listener?.onDisconnected(reason)
    }

    fun notifyRaw(uuid: String, bytes: ByteArray) { listener?.onNotification(uuid, bytes) }

    fun notifySealed(chr: Int, uuid: String, plain: ByteArray) {
        val s = server ?: return
        notifyRaw(uuid, s.seal(chr, plain))
    }

    fun result(id: Int, stage: Int, code: Int = 0) =
        notifySealed(Proto.CHR_RESULT, Proto.RESULT_UUID, byteArrayOf(id.toByte(), stage.toByte(), code.toByte(), 0))

    fun status(plain: ByteArray = statusBytes()) = notifySealed(Proto.CHR_STATUS, Proto.STATUS_UUID, plain)

    fun log(text: String) = notifySealed(Proto.CHR_LOG, Proto.LOG_UUID, text.toByteArray())

    fun ops(): List<Int> = received.map { it[0].toInt() and 0xFF }

    // ---- handshake ----

    private fun mac(label: String, k: ByteArray = pairingKey ?: key): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(k, "HmacSHA256"))
            doFinal(label.toByteArray(Charsets.US_ASCII) + cn + sn)
        }

    // The device end, written out: Kp = SHA-256(salt || shared x || client key || device key).
    private fun exchange(clientPub: ByteArray) {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val own = Keyx.encode(pair.public as ECPublicKey)
        val point = ECPoint(BigInteger(1, clientPub.copyOfRange(1, 33)), BigInteger(1, clientPub.copyOfRange(33, 65)))
        val peer = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, (pair.public as ECPublicKey).params))
        val z = KeyAgreement.getInstance("ECDH").run { init(pair.private); doPhase(peer, true); generateSecret() }
        pairingKey = MessageDigest.getInstance("SHA-256").digest("webasto-prov-ecdh-v1".toByteArray() + z + clientPub + own)
        notifyRaw(Proto.AUTH_UUID, byteArrayOf(Keyx.MSG.toByte()) + own)
    }

    private fun auth(b: ByteArray) {
        if (silentAuth) return
        when (b[0].toInt()) {
            Keyx.MSG -> if (pairingOpen && b.size == Keyx.LEN) exchange(b.copyOfRange(1, b.size))
                else notifyRaw(Proto.AUTH_UUID, byteArrayOf(Proto.FAIL.toByte()))
            Proto.HELLO -> {
                cn = b.copyOfRange(1, 17)
                random.nextBytes(sn)
                notifyRaw(Proto.AUTH_UUID, byteArrayOf(Proto.CHALLENGE.toByte()) + sn + mac("WBS2").copyOf(16))
            }
            Proto.PROOF -> {
                if (rejectProof || !mac("WBC2").copyOf(16).contentEquals(b.copyOfRange(1, 17))) {
                    notifyRaw(Proto.AUTH_UUID, byteArrayOf(Proto.FAIL.toByte()))
                    return
                }
                server = Session(mac("WBK2").copyOf(16), sendDir = Proto.TO_CLIENT, recvDir = Proto.TO_SERVER)
                val info = byteArrayOf(1, role.toByte(), Transport.CAN.toByte()) + fw.toByteArray()
                notifyRaw(Proto.AUTH_UUID, byteArrayOf(Proto.OK.toByte()) + server!!.seal(Proto.CHR_INFO, info))
            }
        }
    }

    // ---- commands ----

    private fun command(sealed: ByteArray) {
        val pt = server!!.open(Proto.CHR_COMMAND, sealed) ?: error("command frame rejected")
        received.add(pt)
        val op = pt[0].toInt() and 0xFF
        val id = pt[1].toInt() and 0xFF
        val args = pt.copyOfRange(2, pt.size)
        if (op in silentOps) return
        if (handler?.invoke(op, id, args) == true) return
        when (op) {
            Proto.OP_BULK -> bulkCommand(id, args)
            Proto.OP_HISTORY_GET -> {
                result(id, 0)
                historyFrames(id).forEach { notifySealed(Proto.CHR_HISTORY, Proto.HISTORY_UUID, it) }
                result(id, 3, 1)
            }
            Proto.OP_TRIPS_GET -> {
                result(id, 0)
                tripFrames(id).forEach { notifySealed(Proto.CHR_HISTORY, Proto.HISTORY_UUID, it) }
                result(id, 3, 1)
            }
            else -> for (stage in 0..2) result(id, stage).also { if (stage == 2) result(id, 3, 1) }
        }
    }
}

object TestFrames {
    private fun u16(x: Int) = byteArrayOf(x.toByte(), (x shr 8).toByte())
    private fun u32(x: Long) = ByteArray(4) { (x ushr (8 * it)).toByte() }

    // 53 byte Status: heating (phase 2), odometer, interior 20.5 degC.
    fun status(odometerKm: Long, ignition: Boolean = false, phase: Int = 2, lastCmd: Int = 0): ByteArray {
        val b = ByteArray(53)
        b[0] = 1
        b[1] = (phase or (if (ignition) 0x80 else 0) or 0x40).toByte()
        u16(205).copyInto(b, 10)
        for (i in 0 until 4) b[20 + i] = (odometerKm ushr (8 * i)).toByte()
        b[24] = 21
        b[32] = lastCmd.toByte()
        return b
    }

    // Header, data chunks of 16 byte records (10 s samples) and the end marker.
    // gapAt: drop the packet at this position, as a lost notification would.
    fun history(cmdId: Int, records: Int, perChunk: Int, gapAt: Int = -1): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        frames.add(byteArrayOf(0, 0, 3, cmdId.toByte()) + u16(records) + u16(0) + u32(0) + u32(0xFFFFFFFFL) + byteArrayOf(10, 120, 16))
        var left = records
        var chunks = 1
        while (left > 0) {
            val n = minOf(perChunk, left)
            var p = byteArrayOf(1, (frames.size and 255).toByte())
            repeat(n) { p += record(left - it) }
            left -= n
            chunks++
            frames.add(p)
        }
        frames.add(byteArrayOf(2, (frames.size and 255).toByte()) + u16(chunks) + u16(records) + byteArrayOf(0))
        if (gapAt >= 0) frames.removeAt(gapAt)
        return frames
    }

    private fun record(k: Int): ByteArray =
        byteArrayOf(0x0A, 100) + u16(k) + u16(200 + k) + byteArrayOf((80 + 2 * 5).toByte(), 1) + u16(12_600) + u16(0) + u16(0xFFFF) + u16(0xFFFF)

    // n trips of 19 bytes, oldest first, then the end marker.
    fun trips(n: Int): List<ByteArray> {
        val data = ByteArray(n * 19)
        for (i in 0 until n) {
            val o = i * 19
            u32(i + 1L).copyInto(data, o)
            u32(1_700_000_000L + i * 3600).copyInto(data, o + 4)
            u32(1_700_000_000L + i * 3600 + 600).copyInto(data, o + 8)
            val s = 1000 + i * 10
            byteArrayOf(s.toByte(), (s shr 8).toByte(), 0).copyInto(data, o + 12)
            byteArrayOf((s + 5).toByte(), ((s + 5) shr 8).toByte(), 0).copyInto(data, o + 15)
            data[o + 18] = 4
        }
        return listOf(byteArrayOf(3, 0) + data, byteArrayOf(2, 1) + u16(1) + u16(n) + byteArrayOf(0))
    }
}
