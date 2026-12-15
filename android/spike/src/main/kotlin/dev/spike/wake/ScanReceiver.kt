package dev.spike.wake

import android.bluetooth.BluetoothDevice
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock

class ScanReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val t0 = SystemClock.elapsedRealtime()
        val type = intent.getIntExtra(BluetoothLeScanner.EXTRA_CALLBACK_TYPE, -1)
        val error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0)
        if (error != 0) SpikeLog.add(context, "SCAN_ERROR code=$error")
        if (type != ScanSettings.CALLBACK_TYPE_FIRST_MATCH) {
            if (type == ScanSettings.CALLBACK_TYPE_MATCH_LOST) SpikeLog.add(context, "LOST t=$t0")
            return
        }
        @Suppress("DEPRECATION")
        val device = intent.getParcelableArrayListExtra<ScanResult>(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
            ?.firstOrNull()?.device
        val mode = Store.mode(context)
        SpikeLog.add(context, "WAKE t=$t0 mode=$mode mac=${device?.address}")
        if (device == null) return
        val key = Store.key(context)
        if (key == null) {
            SpikeLog.add(context, "FAIL key missing")
            return
        }
        if (!Link.gate.compareAndSet(false, true)) {
            SpikeLog.add(context, "IGNORED link running")
            return
        }
        if (mode == "fgs") startService(context, device, t0) else runHere(context, device, key, t0)
    }

    private fun runHere(context: Context, device: BluetoothDevice, key: ByteArray, t0: Long) {
        val pending = goAsync()
        Link(context.applicationContext, device, key, t0) { pending.finish() }.start()
    }

    private fun startService(context: Context, device: BluetoothDevice, t0: Long) {
        try {
            context.startForegroundService(
                Intent(context, LinkService::class.java).putExtra("device", device).putExtra("t0", t0)
            )
        } catch (e: Exception) {
            Link.gate.set(false)
            SpikeLog.add(context, "FGS_DENIED ${e.javaClass.name}: ${e.message}")
        }
    }
}
