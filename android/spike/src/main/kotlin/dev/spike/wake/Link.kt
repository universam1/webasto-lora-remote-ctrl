package dev.spike.wake

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import webasto.protocol.Handshake
import webasto.protocol.Proto
import webasto.protocol.Session
import webasto.protocol.parseStatus

// One link attempt: connect, MTU, services, handshake, first Status, disconnect. Every line carries dt in ms since WAKE.
// onDone runs once, after close. The gate is taken by the caller before start() and released here.
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class Link(
    private val ctx: Context,
    private val device: BluetoothDevice,
    private val key: ByteArray,
    private val t0: Long,
    private val onDone: () -> Unit,
) {
    companion object {
        val gate = AtomicBoolean(false)
        private const val TIMEOUT_MS = 12_000L
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private class Op(val name: String, val run: () -> Boolean)

    private val main = Handler(Looper.getMainLooper())
    private val ops = ArrayDeque<Op>()
    private var current: Op? = null
    private var gatt: BluetoothGatt? = null
    private var step = "START"
    private var finished = false
    private var closed = false
    private val cn = Handshake.randomNonce()
    private var sk: ByteArray? = null
    private var session: Session? = null
    private var auth: BluetoothGattCharacteristic? = null
    private var chrs = emptyMap<UUID, BluetoothGattCharacteristic>()

    private fun log(msg: String) = SpikeLog.add(ctx, "$msg dt=${SystemClock.elapsedRealtime() - t0}")

    fun start() {
        main.postDelayed({ synchronized(this) { if (!finished) { log("TIMEOUT $step"); finish() } } }, TIMEOUT_MS)
        synchronized(this) {
            step = "CONNECT"
            try {
                gatt = device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
                if (gatt == null) fail("connect", "null gatt")
            } catch (e: Exception) {
                fail("connect", e.toString())
            }
        }
    }

    private fun fail(what: String, detail: String) {
        if (finished) return
        log("FAIL $what $detail")
        finish()
    }

    private fun finish() {
        if (finished) return
        finished = true
        main.removeCallbacksAndMessages(null)
        val g = gatt
        if (g == null) { close(); return }
        runCatching { g.disconnect() }
        main.postDelayed({ synchronized(this) { close() } }, 1500)
    }

    private fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        runCatching { gatt?.close() }
        gate.set(false)
        onDone()
    }

    // GATT operations run one at a time; the next starts when the callback of the previous one arrives.
    private fun enqueue(name: String, run: () -> Boolean) {
        ops.add(Op(name, run))
        pump()
    }

    private fun pump() {
        if (finished || current != null) return
        val op = ops.removeFirstOrNull() ?: return
        current = op
        step = op.name
        val ok = try { op.run() } catch (e: Exception) { fail(op.name, e.toString()); return }
        if (!ok) fail(op.name, "rejected")
    }

    private fun opDone(status: Int) {
        val op = current ?: return
        current = null
        if (status != BluetoothGatt.GATT_SUCCESS) { fail(op.name, "status=$status"); return }
        step = "${op.name}_OK"
        pump()
    }

    private fun subscribe(chr: BluetoothGattCharacteristic?) {
        chr ?: return
        enqueue("SUB_${chr.uuid.toString().substring(4, 8)}") {
            val d = chr.getDescriptor(CCCD)
            if (d == null) false else {
                gatt!!.setCharacteristicNotification(chr, true)
                d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                gatt!!.writeDescriptor(d)
            }
        }
    }

    private fun write(name: String, chr: BluetoothGattCharacteristic, bytes: ByteArray) {
        enqueue(name) {
            chr.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            chr.value = bytes
            gatt!!.writeCharacteristic(chr)
        }
    }

    private fun onAuth(v: ByteArray) {
        val a = auth ?: return
        if (v.isEmpty()) return
        when (v[0].toInt()) {
            Proto.CHALLENGE -> {
                val p = Handshake.proof(key, cn, v) ?: return fail("auth", "bad challenge or server MAC")
                sk = p.sk
                write("PROOF", a, p.message)
            }
            Proto.OK -> {
                val s = sk ?: return fail("auth", "OK before CHALLENGE")
                val acc = Handshake.accept(s, v) ?: return fail("auth", "bad OK frame")
                session = acc.session
                log("AUTH_OK role=${acc.info.role} fw=${acc.info.fw}")
                subscribe(chrs[UUID.fromString(Proto.HISTORY_UUID)])
                subscribe(chrs[UUID.fromString(Proto.RESULT_UUID)])
                subscribe(chrs[UUID.fromString(Proto.STATUS_UUID)])
            }
            Proto.FAIL -> fail("auth", "FAIL frame")
        }
    }

    private fun onStatus(v: ByteArray) {
        val pt = session?.open(Proto.CHR_STATUS, v)
        if (pt == null) { log("STATUS_DROP len=${v.size}"); return }
        val st = parseStatus(pt) ?: return fail("status", "unparsable len=${pt.size}")
        log("STATUS odo=${st.odometerKm ?: "?"} phase=${st.phase}")
        finish()
    }

    private fun notified(uuid: UUID, v: ByteArray) = synchronized(this) {
        if (finished) return@synchronized
        when (uuid.toString()) {
            Proto.AUTH_UUID -> onAuth(v)
            Proto.STATUS_UUID -> onStatus(v)
        }
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = synchronized(this@Link) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (finished) return@synchronized
                log("CONNECTED")
                step = "MTU"
                if (!g.requestMtu(247)) fail("mtu", "rejected")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (finished) close() else fail(step, "disconnected status=$status")
            } else if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(step, "status=$status")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = synchronized(this@Link) {
            if (finished) return@synchronized
            if (status != BluetoothGatt.GATT_SUCCESS) return@synchronized fail("mtu", "status=$status")
            log("MTU $mtu")
            step = "SERVICES"
            if (!g.discoverServices()) fail("services", "rejected")
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = synchronized(this@Link) {
            if (finished) return@synchronized
            if (status != BluetoothGatt.GATT_SUCCESS) return@synchronized fail("services", "status=$status")
            val svc: BluetoothGattService = g.getService(UUID.fromString(Proto.SERVICE_UUID))
                ?: return@synchronized fail("services", "service not found")
            chrs = svc.characteristics.associateBy { it.uuid }
            auth = chrs[UUID.fromString(Proto.AUTH_UUID)] ?: return@synchronized fail("services", "no Auth characteristic")
            log("SERVICES")
            subscribe(auth)
            write("HELLO", auth!!, Handshake.hello(cn))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
            synchronized(this@Link) { opDone(status) }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            synchronized(this@Link) { opDone(status) }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            notified(c.uuid, value)
        }

        @Deprecated("API 33 uses the overload with the value")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            c.value?.let { notified(c.uuid, it.copyOf()) }
        }
    }
}
