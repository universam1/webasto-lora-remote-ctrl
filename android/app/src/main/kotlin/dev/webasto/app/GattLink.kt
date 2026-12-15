package dev.webasto.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import webasto.protocol.CommandResult
import webasto.protocol.Commands
import webasto.protocol.Handshake
import webasto.protocol.Proto
import webasto.protocol.Session
import webasto.protocol.Stage
import webasto.protocol.Status
import webasto.protocol.Trip
import webasto.protocol.TripFeed
import webasto.protocol.TripReader
import webasto.protocol.parseResult
import webasto.protocol.parseStatus

// ReceiverLink over GATT. The caller's thread runs the whole visit and blocks on one GATT operation at a time; the
// binder callbacks only complete the pending operation or queue a notification. Sealed notifications share one
// counter, so they are opened in arrival order by this thread and never from the callbacks.
@SuppressLint("MissingPermission")
class GattLink(
    private val ctx: Context,
    private val device: BluetoothDevice,
    private val key: ByteArray,
    private val deadline: Deadline,
    private val log: (String) -> Unit,
) : ReceiverLink {
    private sealed interface Frame {
        class Data(val uuid: UUID, val bytes: ByteArray) : Frame
        class Lost(val why: String) : Frame
    }

    private val frames = LinkedBlockingQueue<Frame>()
    private val disconnected = CountDownLatch(1)
    private var gatt: BluetoothGatt? = null
    private enum class Kind { CONNECT, MTU, SERVICES, DESCRIPTOR, WRITE }

    // The operation in flight; a callback of another kind does not complete it.
    @Volatile private var pending: Pair<Kind, CompletableFuture<Int>>? = null
    @Volatile private var lost: String? = null
    private var chrs = emptyMap<UUID, BluetoothGattCharacteristic>()
    private var session: Session? = null
    private var cmdId = 0

    private var status: Status? = null
    private val results = mutableListOf<CommandResult>()
    private var reader: TripReader? = null
    private var tripsDone = false
    private var tripsError: String? = null

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                done(Kind.CONNECT, status)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val why = "Verbindung getrennt (Status $status)"
                lost = why
                pending?.second?.completeExceptionally(LinkException(why))
                frames.offer(Frame.Lost(why))
                if (newState == BluetoothProfile.STATE_DISCONNECTED) disconnected.countDown()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            log("MTU $mtu")
            done(Kind.MTU, status)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            done(Kind.SERVICES, status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            done(Kind.DESCRIPTOR, status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            done(Kind.WRITE, status)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            frames.offer(Frame.Data(c.uuid, value))
        }
    }

    private fun done(kind: Kind, status: Int) {
        pending?.takeIf { it.first == kind }?.second?.complete(status)
    }

    private fun <T> await(f: CompletableFuture<T>): T = try {
        f.get(deadline.remainingMs(), TimeUnit.MILLISECONDS)
    } catch (e: TimeoutException) {
        throw LinkException(Texts.TIMEOUT)
    } catch (e: ExecutionException) {
        throw e.cause as? LinkException ?: LinkException(e.cause?.message ?: "Fehler")
    }

    // Starts one GATT operation and waits for its callback.
    private fun op(name: String, kind: Kind, start: () -> Boolean) {
        lost?.let { throw LinkException(it) }
        val f = CompletableFuture<Int>()
        pending = kind to f
        if (!start()) throw LinkException("$name abgelehnt")
        val st = await(f)
        if (st != BluetoothGatt.GATT_SUCCESS) throw LinkException("$name fehlgeschlagen (Status $st)")
    }

    private fun subscribe(chr: BluetoothGattCharacteristic) = op("Abonnieren", Kind.DESCRIPTOR) {
        val d = chr.getDescriptor(CCCD) ?: return@op false
        gatt!!.setCharacteristicNotification(chr, true) &&
            gatt!!.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
    }

    private fun write(chr: BluetoothGattCharacteristic, bytes: ByteArray) = op("Schreiben", Kind.WRITE) {
        gatt!!.writeCharacteristic(chr, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
    }

    private fun nextData(): Frame.Data {
        val f = frames.poll(deadline.remainingMs(), TimeUnit.MILLISECONDS) ?: throw LinkException(Texts.TIMEOUT)
        if (f is Frame.Lost) throw LinkException(f.why)
        return f as Frame.Data
    }

    private fun chrOf(uuid: UUID): Int = when (uuid.toString()) {
        Proto.STATUS_UUID -> Proto.CHR_STATUS
        Proto.RESULT_UUID -> Proto.CHR_RESULT
        Proto.HISTORY_UUID -> Proto.CHR_HISTORY
        else -> -1
    }

    private fun chr(uuid: String): BluetoothGattCharacteristic =
        chrs[UUID.fromString(uuid)] ?: throw LinkException("Characteristic fehlt")

    // Opens and handles sealed notifications until done() holds.
    private fun pumpUntil(done: () -> Boolean) {
        while (!done()) {
            val f = nextData()
            val n = chrOf(f.uuid)
            if (n < 0) continue
            val pt = session!!.open(n, f.bytes)
            if (pt == null) {
                log("DROP chr=$n len=${f.bytes.size}")
                continue
            }
            when (n) {
                Proto.CHR_STATUS -> if (status == null) status = parseStatus(pt) ?: throw LinkException("Status nicht lesbar")
                Proto.CHR_RESULT -> parseResult(pt)?.let { results.add(it) }
                Proto.CHR_HISTORY -> reader?.let { r ->
                    when (val feed = r.feed(pt)) {
                        TripFeed.More -> {}
                        TripFeed.Done -> tripsDone = true
                        is TripFeed.Error -> tripsError = feed.reason
                    }
                }
            }
        }
    }

    override fun open(): Status {
        op("Verbinden", Kind.CONNECT) {
            gatt = device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
            gatt != null
        }
        log("CONNECTED")
        op("MTU", Kind.MTU) { gatt!!.requestMtu(247) }
        op("Dienste", Kind.SERVICES) { gatt!!.discoverServices() }
        val svc = gatt!!.getService(UUID.fromString(Proto.SERVICE_UUID)) ?: throw LinkException("Receiver-Dienst nicht gefunden")
        chrs = svc.characteristics.associateBy { it.uuid }

        val auth = chr(Proto.AUTH_UUID)
        subscribe(auth)
        val cn = Handshake.randomNonce()
        write(auth, Handshake.hello(cn))
        val challenge = nextData().bytes
        val proof = Handshake.proof(key, cn, challenge) ?: throw LinkException(Texts.WRONG_PASSPHRASE)
        write(auth, proof.message)
        val ok = nextData().bytes
        val accepted = Handshake.accept(proof.sk, ok) ?: throw LinkException(Texts.WRONG_PASSPHRASE)
        session = accepted.session
        log("AUTH_OK role=${accepted.info.role} fw=${accepted.info.fw}")
        if (accepted.info.role != ROLE_RECEIVER) throw LinkException(Texts.NOT_A_RECEIVER)

        chrs[UUID.fromString(Proto.HISTORY_UUID)]?.let { subscribe(it) }
        subscribe(chr(Proto.RESULT_UUID))
        subscribe(chr(Proto.STATUS_UUID))
        pumpUntil { status != null }
        return status!!
    }

    // Seals and writes a command, then waits for its final result.
    private fun command(build: (Int) -> ByteArray): CommandResult {
        cmdId = Commands.nextCmdId(cmdId)
        val id = cmdId
        write(chr(Proto.COMMAND_UUID), session!!.seal(Proto.CHR_COMMAND, build(id)))
        pumpUntil { results.any { it.cmdId == id && it.final } }
        return results.last { it.cmdId == id && it.final }
    }

    override fun setTime(epochS: Long): Int = command { Commands.timeSet(it, epochS) }.result

    override fun getTrips(): List<Trip> {
        val r = TripReader()
        reader = r
        cmdId = Commands.nextCmdId(cmdId)
        val id = cmdId
        write(chr(Proto.COMMAND_UUID), session!!.seal(Proto.CHR_COMMAND, Commands.tripsGet(id)))
        // The end of the list and the final result can come in either order.
        pumpUntil { tripsDone || tripsError != null || results.any { it.cmdId == id && it.stage == Stage.FAILED } }
        tripsError?.let { throw LinkException(Texts.tripError(it)) }
        results.firstOrNull { it.cmdId == id && it.stage == Stage.FAILED }?.let {
            throw LinkException(
                when (it.result) {
                    RESULT_UNSUPPORTED -> Texts.FIRMWARE_TOO_OLD
                    RESULT_BUSY -> Texts.COMMAND_RUNNING
                    else -> Texts.tripsFailed("Ergebnis ${it.result}")
                }
            )
        }
        return r.result()
    }

    override fun close() {
        val g = gatt ?: return
        runCatching { g.disconnect() }
        if (lost == null) disconnected.await(1500, TimeUnit.MILLISECONDS)
        runCatching { g.close() }
        gatt = null
    }

    companion object {
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val ROLE_RECEIVER = 0
        private const val RESULT_UNSUPPORTED = 4
        private const val RESULT_BUSY = 5
    }
}
