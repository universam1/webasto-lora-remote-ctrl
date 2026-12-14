package dev.poc.scan

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ParcelUuid
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID

/**
 * Variant B of the presence test: a BLE scan with a PendingIntent instead of the CompanionDeviceManager.
 * Control by adb, no taps needed:  am start -n dev.poc.scan/.MainActivity --es scan low_power|balanced|low_latency|stop
 */
class MainActivity : Activity() {
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 48, 24, 24) }
        fun button(label: String, action: () -> Unit) = root.addView(
            Button(this).apply { text = label; setOnClickListener { action() } },
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        button("1. Permission") { requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_SCAN), 1) }
        button("Start scan LOW_POWER") { control("low_power") }
        button("Start scan BALANCED") { control("balanced") }
        button("Start scan LOW_LATENCY") { control("low_latency") }
        button("Stop scan") { control("stop") }
        button("Refresh log") { refresh() }
        logView = TextView(this).apply { textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE }
        root.addView(ScrollView(this).apply { addView(logView) })
        setContentView(root)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun handle(intent: Intent?) {
        intent?.getStringExtra("scan")?.let { control(it) }
    }

    private fun refresh() {
        logView.text = PocLog.tail(this)
    }

    private fun log(msg: String) {
        PocLog.add(this, msg)
        refresh()
    }

    private fun control(mode: String) {
        val scanner = getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner
        if (scanner == null) {
            log("no scanner (Bluetooth off?)")
            return
        }
        try {
            if (mode == "stop") {
                scanner.stopScan(pendingIntent(this))
                log("stopScan")
                return
            }
            val scanMode = when (mode) {
                "low_latency", "all", "first", "firstlost", "firstlost_aggr" -> ScanSettings.SCAN_MODE_LOW_LATENCY
                "balanced" -> ScanSettings.SCAN_MODE_BALANCED
                else -> ScanSettings.SCAN_MODE_LOW_POWER
            }
            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
            val builder = ScanSettings.Builder().setScanMode(scanMode).setLegacy(true)
            val first = ScanSettings.CALLBACK_TYPE_FIRST_MATCH
            val lost = ScanSettings.CALLBACK_TYPE_MATCH_LOST
            when (mode) {
                "first" -> builder.setCallbackType(first)
                "firstlost", "firstlost_lp" -> builder.setCallbackType(first or lost)
                "firstlost_aggr" -> builder.setCallbackType(first or lost).setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                "all" -> Unit
                else -> builder.setCallbackType(first or lost)
                    .setMatchMode(ScanSettings.MATCH_MODE_STICKY)
                    .setNumOfMatches(ScanSettings.MATCH_NUM_ONE_ADVERTISEMENT)
            }
            val settings = builder.build()
            val rc = scanner.startScan(listOf(filter), settings, pendingIntent(this))
            log("startScan $mode rc=$rc (0 is ok)")
        } catch (e: Exception) {
            log("scan $mode failed: $e")
        }
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("7a1c0001-5b2e-4c1a-9d3f-0a1b2c3d4e5f")
        private const val ACTION = "dev.poc.scan.SCAN_RESULT"

        /** Explicit and mutable: the system adds the scan result extras. Start and stop must use the same one. */
        fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 0,
            Intent(context, ScanReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
    }
}
