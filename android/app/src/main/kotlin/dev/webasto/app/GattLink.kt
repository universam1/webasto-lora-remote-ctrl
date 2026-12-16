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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import webasto.protocol.Proto

// GattTransport over BluetoothGatt. One GATT operation is in flight at a time (Android drops overlapping ones); the
// binder callbacks only complete the pending operation or hand a notification to the listener, which queues it.
// Every connect() makes a new handle, and a callback of an older handle is ignored.
@SuppressLint("MissingPermission")
class GattLink(
    private val ctx: Context,
    private val device: BluetoothDevice,
    private val log: (String) -> Unit = {},
) : GattTransport {
    override var listener: GattTransport.Listener? = null

    private enum class Kind { CONNECT, MTU, SERVICES, DESCRIPTOR, WRITE, READ }

    private inner class Link {
        var gatt: BluetoothGatt? = null
        @Volatile var pending: Pair<Kind, CompletableDeferred<Int>>? = null
        @Volatile var lost: String? = null
        @Volatile var readValue: ByteArray? = null
        val disconnected = CompletableDeferred<Unit>()
        var chrs = emptyMap<UUID, BluetoothGattCharacteristic>()
        @Volatile var mtu = 23

        private fun done(kind: Kind, status: Int) {
            pending?.takeIf { it.first == kind }?.second?.complete(status)
        }

        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    done(Kind.CONNECT, status)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    val why = "Verbindung getrennt (Status $status)"
                    val first = lost == null
                    lost = why
                    pending?.second?.completeExceptionally(LinkException(why))
                    if (first && link === this@Link) listener?.onDisconnected(why)
                    if (newState == BluetoothProfile.STATE_DISCONNECTED) disconnected.complete(Unit)
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                log("MTU $mtu")
                if (status == BluetoothGatt.GATT_SUCCESS) this@Link.mtu = mtu
                done(Kind.MTU, status)
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = done(Kind.SERVICES, status)

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = done(Kind.DESCRIPTOR, status)

            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = done(Kind.WRITE, status)

            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                readValue = value
                done(Kind.READ, status)
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
                if (link === this@Link) listener?.onNotification(c.uuid.toString().lowercase(), value)
            }
        }
    }

    @Volatile private var mtuRequest = DEFAULT_MTU

    override val mtu: Int get() = link?.mtu ?: 23

    override fun requestMtuOnConnect(mtu: Int) { mtuRequest = mtu }

    private val opLock = Mutex()
    @Volatile private var link: Link? = null

    private suspend fun op(l: Link, name: String, kind: Kind, timeoutMs: Long = OP_TIMEOUT_MS, start: () -> Boolean) {
        opLock.withLock {
            l.lost?.let { throw LinkException(it) }
            val f = CompletableDeferred<Int>()
            l.pending = kind to f
            if (!start()) throw LinkException("$name abgelehnt")
            val st = try {
                withTimeout(timeoutMs) { f.await() }
            } catch (e: TimeoutCancellationException) {
                throw LinkException(Texts.TIMEOUT, FailReason.TIMEOUT)
            }
            if (st != BluetoothGatt.GATT_SUCCESS) throw LinkException("$name fehlgeschlagen (Status $st)")
        }
    }

    private fun current(): Link = link ?: throw LinkException(Texts.NOT_CONNECTED)

    private fun chr(l: Link, uuid: String): BluetoothGattCharacteristic =
        l.chrs[UUID.fromString(uuid)] ?: throw LinkException("Characteristic fehlt")

    override suspend fun connect() {
        disconnect()
        val l = Link()
        link = l
        op(l, "Verbinden", Kind.CONNECT, CONNECT_TIMEOUT_MS) {
            l.gatt = device.connectGatt(ctx, false, l.cb, BluetoothDevice.TRANSPORT_LE)
            l.gatt != null
        }
        log("CONNECTED")
        if (mtuRequest > 0) op(l, "MTU", Kind.MTU) { l.gatt!!.requestMtu(mtuRequest) }
        op(l, "Dienste", Kind.SERVICES) { l.gatt!!.discoverServices() }
        val svc = l.gatt!!.getService(UUID.fromString(Proto.SERVICE_UUID)) ?: throw LinkException("Receiver-Dienst nicht gefunden")
        l.chrs = svc.characteristics.associateBy { it.uuid }
    }

    override fun hasCharacteristic(uuid: String): Boolean = link?.chrs?.containsKey(UUID.fromString(uuid)) == true

    override suspend fun read(uuid: String): ByteArray {
        val l = current()
        val c = chr(l, uuid)
        l.readValue = null
        op(l, "Lesen", Kind.READ) { l.gatt!!.readCharacteristic(c) }
        return l.readValue ?: throw LinkException("Lesen fehlgeschlagen")
    }

    override suspend fun write(uuid: String, bytes: ByteArray) {
        val l = current()
        val c = chr(l, uuid)
        op(l, "Schreiben", Kind.WRITE) {
            l.gatt!!.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        }
    }

    override suspend fun writeNoResponse(uuid: String, bytes: ByteArray) {
        val l = current()
        val c = chr(l, uuid)
        op(l, "Schreiben", Kind.WRITE) {
            l.gatt!!.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
        }
    }

    // There is no callback for the new interval; the controller takes a moment to apply it.
    override suspend fun setHighPriority(high: Boolean) {
        val l = current()
        l.gatt!!.requestConnectionPriority(if (high) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        delay(PRIORITY_SETTLE_MS)
    }

    private suspend fun setNotify(uuid: String, enable: Boolean) {
        val l = current()
        val c = chr(l, uuid)
        op(l, "Abonnieren", Kind.DESCRIPTOR) {
            val d = c.getDescriptor(CCCD) ?: return@op false
            val value = if (enable) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            l.gatt!!.setCharacteristicNotification(c, enable) && l.gatt!!.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
        }
    }

    override suspend fun subscribe(uuid: String) = setNotify(uuid, true)

    override suspend fun unsubscribe(uuid: String) = setNotify(uuid, false)

    override suspend fun disconnect() {
        val l = link ?: return
        link = null
        val g = l.gatt ?: return
        runCatching { g.disconnect() }
        if (l.lost == null) withTimeoutOrNull(DISCONNECT_WAIT_MS) { l.disconnected.await() }
        runCatching { g.close() }
    }

    private companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val DEFAULT_MTU = 247
        const val PRIORITY_SETTLE_MS = 600L
        const val OP_TIMEOUT_MS = 8_000L
        const val CONNECT_TIMEOUT_MS = 12_000L
        const val DISCONNECT_WAIT_MS = 1_500L
    }
}
