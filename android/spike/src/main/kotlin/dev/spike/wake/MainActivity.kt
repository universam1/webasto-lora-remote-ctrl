package dev.spike.wake

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.ParcelUuid
import java.util.UUID
import webasto.protocol.Proto

// adb: am start -n dev.spike.wake/.MainActivity --es key <64 hex> --es mode rx|fgs
class MainActivity : Activity() {
    private val perms = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = intent.getStringExtra("key")
        val mode = intent.getStringExtra("mode")
        if (key != null && !Regex("[0-9a-fA-F]{64}").matches(key)) {
            SpikeLog.add(this, "BAD_KEY expected 64 hex chars, got ${key.length}")
        } else {
            Store.save(this, key, mode)
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startAndFinish() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        startAndFinish()
    }

    private fun startAndFinish() {
        startScan()
        finish()
    }

    private fun startScan() {
        val scanner = getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner
        if (scanner == null) {
            SpikeLog.add(this, "SCAN_FAIL no scanner (Bluetooth off?)")
            return
        }
        try {
            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID.fromString(Proto.SERVICE_UUID))).build()
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setLegacy(true)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_FIRST_MATCH or ScanSettings.CALLBACK_TYPE_MATCH_LOST)
                .setMatchMode(ScanSettings.MATCH_MODE_STICKY)
                .setNumOfMatches(ScanSettings.MATCH_NUM_ONE_ADVERTISEMENT)
                .build()
            scanner.stopScan(pendingIntent(this))
            val rc = scanner.startScan(listOf(filter), settings, pendingIntent(this))
            SpikeLog.add(this, "SCAN_START rc=$rc (0 is ok) mode=${Store.mode(this)} key=${Store.key(this) != null}")
        } catch (e: Exception) {
            SpikeLog.add(this, "SCAN_FAIL $e")
        }
    }

    companion object {
        private const val ACTION = "dev.spike.wake.SCAN_RESULT"

        // Explicit and mutable: the system adds the scan result extras.
        fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 0,
            Intent(context, ScanReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
    }
}
