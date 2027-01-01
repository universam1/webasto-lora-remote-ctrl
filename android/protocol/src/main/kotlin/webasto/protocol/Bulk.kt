package webasto.protocol

import java.util.Locale
import java.util.zip.CRC32

// Bulk transfer v0 on the BULK characteristic (client to device: write without response, device to client: notify).
// Data frame: [offset u32 LE][payload]. Notifications: [1][offset u32][crc32 u32] ACK, [2][expected u32] NAK,
// [3][bytes u32][rxMs u32][flashMs u32] DONE. The command that opens the transfer is OP_BULK (Commands.bulkTest).
object Bulk {
    const val SUB_ABORT = 0
    const val SUB_TEST = 1
    const val SUB_OTA_START = 2
    const val SUB_OTA_FINISH = 3

    const val MODE_SINK = 0
    const val MODE_FLASH = 1

    const val NOTE_ACK = 1
    const val NOTE_NAK = 2
    const val NOTE_DONE = 3

    // Bytes of the offset in front of the payload.
    const val HEADER = 4
    const val MAX_WINDOW = 65535
    const val DEFAULT_TOTAL = 262144
    const val RUN_TIMEOUT_MS = 30_000L

    // Largest whole frame the device takes (offset and payload), and the first byte of an image (esp_ota_write checks it).
    const val MAX_FRAME = 512
    const val IMAGE_MAGIC = 0xE9

    // Largest payload that fits one ATT write at this MTU (ATT payload = mtu - 3, minus the offset).
    fun maxPayload(mtu: Int): Int = (mtu - 3 - HEADER).coerceAtLeast(0)

    // [offset u32 LE][data[from until from+len]]
    fun frame(offset: Int, data: ByteArray, from: Int, len: Int): ByteArray {
        val out = ByteArray(HEADER + len)
        for (i in 0 until HEADER) out[i] = (offset ushr (8 * i)).toByte()
        System.arraycopy(data, from, out, HEADER, len)
        return out
    }

    // Deterministic pseudo random bytes (xorshift32), the same for a seed on every run. image: the first byte is 0xE9,
    // as flash mode needs.
    fun payload(total: Int, seed: Int = 1, image: Boolean = false): ByteArray {
        var x = if (seed == 0) 1 else seed
        return ByteArray(total) {
            x = x xor (x shl 13)
            x = x xor (x ushr 17)
            x = x xor (x shl 5)
            (x ushr 11).toByte()
        }.also { if (image && it.isNotEmpty()) it[0] = IMAGE_MAGIC.toByte() }
    }

    // CRC-32 (IEEE) of data[0 until len], the value the device reports in an ACK.
    fun crc(data: ByteArray, len: Int = data.size): Long = CRC32().also { it.update(data, 0, len) }.value
}

// OTA over the bulk transfer (docs/ble.md, Firmware update over Bluetooth). The OTA role byte differs from the Info
// role: 1 receiver, 2 sender, 3 light.
object Ota {
    const val ROLE_RECEIVER = 1
    const val ROLE_SENDER = 2
    const val ROLE_LIGHT = 3
    const val FLAG_ZLIB = 1

    // Measured parameters (docs/ble.md): payload 236 = frame 240 with the offset, window 8192 (16384 leaves too little heap on the dummy board), priority high.
    const val WINDOW = 8192
    const val PAYLOAD = 236
    const val MTU = 247

    // Speed assumed at worst for the transfer timeout (bytes per ms); the measured one is about 63.
    const val MIN_BYTES_PER_MS = 20L
    const val BASE_TIMEOUT_MS = 30_000L

    // OTA role byte for an Info role (Role.RECEIVER, Role.SENDER, Role.LIGHT); null for an unknown role.
    fun roleOf(infoRole: Int): Int? = when (infoRole) {
        Role.RECEIVER -> ROLE_RECEIVER
        Role.SENDER -> ROLE_SENDER
        Role.LIGHT -> ROLE_LIGHT
        else -> null
    }

    fun timeoutMs(wireSize: Long): Long = BASE_TIMEOUT_MS + wireSize / MIN_BYTES_PER_MS
}

sealed interface BulkNote {
    class Ack(val offset: Long, val crc: Long) : BulkNote
    class Nak(val expected: Long) : BulkNote
    class Done(val bytes: Long, val rxMs: Long, val flashMs: Long) : BulkNote
}

// Null for a short or unknown notification.
fun parseBulkNote(b: ByteArray): BulkNote? {
    if (b.isEmpty()) return null
    return when (b.u8(0)) {
        Bulk.NOTE_ACK -> if (b.size >= 9) BulkNote.Ack(b.u32(1), b.u32(5)) else null
        Bulk.NOTE_NAK -> if (b.size >= 5) BulkNote.Nak(b.u32(1)) else null
        Bulk.NOTE_DONE -> if (b.size >= 13) BulkNote.Done(b.u32(1), b.u32(5), b.u32(9)) else null
        else -> null
    }
}

// One run. mtu is the requested MTU (23 or less: no request), frame the payload bytes per frame, window the bytes
// that may be in flight beyond the last ACK.
data class BulkParams(
    val mtu: Int,
    val frame: Int,
    val window: Int,
    val highPriority: Boolean,
    val mode: Int,
    val total: Int = Bulk.DEFAULT_TOTAL,
    val timeoutMs: Long = Bulk.RUN_TIMEOUT_MS,
) {
    val requestsMtu: Boolean get() = mtu > 23
}

enum class BulkCrc { OK, BAD, NONE }

enum class BulkFailure { NOT_CONNECTED, BUSY, UNSUPPORTED, DEVICE, TIMEOUT, DISCONNECTED, SEND_FAILED, CRC, PROTOCOL }

// frame is the payload size actually used (capped to the negotiated MTU), mtu the negotiated one. elapsedMs runs from
// the first write to the final DONE on the phone; rxMs and flashMs come from the device.
data class BulkResult(
    val params: BulkParams,
    val frame: Int,
    val mtu: Int,
    val bytes: Int,
    val elapsedMs: Long,
    val rxMs: Long,
    val flashMs: Long,
    val naks: Int,
    val crc: BulkCrc,
    val failure: BulkFailure?,
    val detail: String? = null,
    // The CmdResult code of the device when it answered the opening command with FAILED, else null.
    val code: Int? = null,
) {
    val ok: Boolean get() = failure == null

    // kB/s with 1 kB = 1000 bytes (bytes per ms); 0 for a failed run.
    val kbps: Double get() = if (failure != null || elapsedMs <= 0) 0.0 else bytes.toDouble() / elapsedMs

    companion object {
        fun failed(p: BulkParams, f: BulkFailure, detail: String? = null, mtu: Int = 0, code: Int? = null) =
            BulkResult(p, p.frame, mtu, 0, 0, 0, 0, 0, BulkCrc.NONE, f, detail, code)
    }
}

// The line for logcat and files/bulktest.txt. mtu is the requested value, neg the negotiated one.
fun bulkLine(r: BulkResult): String {
    val p = r.params
    val sb = StringBuilder("BULKTEST")
    sb.append(" mtu=").append(p.mtu)
    sb.append(" frame=").append(r.frame)
    sb.append(" window=").append(p.window)
    sb.append(" prio=").append(if (p.highPriority) "high" else "balanced")
    sb.append(" mode=").append(p.mode)
    sb.append(" total=").append(p.total)
    sb.append(" kbps=").append(String.format(Locale.ROOT, "%.1f", r.kbps))
    sb.append(" rxMs=").append(r.rxMs)
    sb.append(" flashMs=").append(r.flashMs)
    sb.append(" naks=").append(r.naks)
    sb.append(" crc=").append(r.crc.name.lowercase())
    sb.append(" neg=").append(r.mtu)
    r.failure?.let { sb.append(" err=").append(it.name.lowercase()) }
    return sb.toString()
}

// The runs of the adb matrix, ordered by mtu so that a changed MTU needs one reconnect per value.
object BulkMatrix {
    // mtu 247 and 512 x window 4096 and 16384, frame = mtu - 7, priority high, sink, 262144 bytes.
    fun quick(): List<BulkParams> = listOf(247, 512).flatMap { mtu ->
        listOf(4096, 16384).map { w -> BulkParams(mtu, mtu - 7, w, highPriority = true, mode = Bulk.MODE_SINK) }
    }

    // mtu {23, 247, 512} x frame {mtu - 7, 100} x window {2048, 8192, 32768} x priority x mode; flash mode only with a
    // requested MTU, a frame larger than mtu - 7 cannot be sent and is skipped.
    fun full(): List<BulkParams> {
        val out = mutableListOf<BulkParams>()
        for (mtu in listOf(23, 247, 512)) {
            for (frame in listOf(mtu - 7, 100).distinct().filter { it <= mtu - 7 }) {
                for (window in listOf(2048, 8192, 32768)) {
                    for (high in listOf(false, true)) {
                        for (mode in listOf(Bulk.MODE_SINK, Bulk.MODE_FLASH)) {
                            if (mode == Bulk.MODE_FLASH && mtu < 247) continue
                            out.add(BulkParams(mtu, frame, window, high, mode))
                        }
                    }
                }
            }
        }
        return out
    }

    // Android negotiates 517 for any request, so the link stays: window x priority x flash write at frame 240.
    fun tune(): List<BulkParams> = listOf(Bulk.MODE_SINK, Bulk.MODE_FLASH).flatMap { mode ->
        listOf(8192, 16384, 32768).flatMap { w ->
            listOf(true, false).map { high -> BulkParams(247, 240, w, high, mode) }
        }
    }

    fun of(name: String?): List<BulkParams> = when (name) {
        "full" -> full()
        "tune" -> tune()
        else -> quick()
    }
}

// The sender of one transfer as a state machine without I/O. The caller asks for frames (nextFrame), writes them one at
// a time and feeds every notification of the device to onNote. A frame may go out while sent - acked < window. A NAK
// resumes from the offset the device expects; an ACK carries the running CRC, which is checked against the data.
class BulkSender(val data: ByteArray, val window: Int, val frame: Int) {
    init {
        require(frame >= 1 && window >= 1 && data.isNotEmpty())
    }

    val total: Int get() = data.size

    // The next offset to send, and the highest offset the device confirmed in order.
    var sent = 0
        private set
    var acked = 0
        private set
    var naks = 0
        private set

    // Bytes written more than once because of a NAK.
    var resent = 0L
        private set
    var done: BulkNote.Done? = null
        private set
    var failure: BulkFailure? = null
        private set
    var failureDetail: String? = null
        private set

    private var maxSent = 0
    private var crcBad = false
    private var finalAckOk = false
    private val running = CRC32()
    private var runningAt = 0

    val finished: Boolean get() = done != null && failure == null

    val crc: BulkCrc get() = when {
        crcBad -> BulkCrc.BAD
        finalAckOk -> BulkCrc.OK
        else -> BulkCrc.NONE
    }

    // The next frame to write, or null while the window is full, everything is sent or the run ended.
    fun nextFrame(): ByteArray? {
        if (failure != null || done != null || sent >= total || sent - acked >= window) return null
        val n = minOf(frame, total - sent)
        val f = Bulk.frame(sent, data, sent, n)
        sent += n
        if (sent > maxSent) maxSent = sent else resent += n
        return f
    }

    fun onNote(note: BulkNote) {
        if (failure != null) return
        when (note) {
            is BulkNote.Ack -> {
                val o = note.offset
                if (o > total) return fail(BulkFailure.PROTOCOL, "ack offset $o beyond $total")
                val off = o.toInt()
                if (note.crc != crcOf(off)) {
                    crcBad = true
                    return fail(BulkFailure.CRC, "crc mismatch at $off")
                }
                if (off > acked) acked = off
                if (off > sent) sent = off
                if (off == total) finalAckOk = true
            }
            is BulkNote.Nak -> {
                val e = note.expected
                if (e > total) return fail(BulkFailure.PROTOCOL, "nak offset $e beyond $total")
                naks++
                val x = e.toInt()
                // The device lost state below what it already confirmed: no way to resume.
                if (x < acked) return fail(BulkFailure.PROTOCOL, "nak $x below ack $acked")
                sent = x
            }
            is BulkNote.Done -> {
                if (note.bytes != total.toLong()) return fail(BulkFailure.PROTOCOL, "done after ${note.bytes} of $total")
                done = note
                acked = total
            }
        }
    }

    // No progress for a while (the last frames of a window were lost, so no NAK came): send again from the last ACK.
    fun restart() {
        if (failure == null && done == null) sent = acked
    }

    // Marks the run failed from outside (device refused, timeout, link lost); the first failure stays.
    fun fail(f: BulkFailure, detail: String? = null) {
        if (failure != null) return
        failure = f
        failureDetail = detail
    }

    private fun crcOf(offset: Int): Long {
        if (offset < runningAt) {
            running.reset()
            runningAt = 0
        }
        running.update(data, runningAt, offset - runningAt)
        runningAt = offset
        return running.value
    }
}
