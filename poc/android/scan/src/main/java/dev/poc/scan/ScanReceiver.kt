package dev.poc.scan

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives the results of the PendingIntent scan. The system starts the process for it, also when the app
 * was dead. Log lines match what poc/presence_test.py waits for: scanMatch (FIRST_MATCH) and scanLost (MATCH_LOST).
 */
class ScanReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val type = intent.getIntExtra(BluetoothLeScanner.EXTRA_CALLBACK_TYPE, -1)
        val error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0)
        val results = intent.getParcelableArrayListExtra(
            BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java
        ).orEmpty()
        val first = results.firstOrNull()
        val name = when (type) {
            1 -> "scanAll"
            2 -> "scanMatch"
            4 -> "scanLost"
            else -> "scanType$type"
        }
        PocLog.add(
            context,
            "$name type=$type n=${results.size} mac=${first?.device?.address} rssi=${first?.rssi} error=$error"
        )
    }
}
