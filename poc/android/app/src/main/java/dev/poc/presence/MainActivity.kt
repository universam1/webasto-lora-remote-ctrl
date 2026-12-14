package dev.poc.presence

import android.Manifest
import android.app.Activity
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.IntentSender
import android.os.Bundle
import android.os.ParcelUuid
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID

class MainActivity : Activity() {
    private lateinit var logView: TextView
    private val cdm by lazy { getSystemService(CompanionDeviceManager::class.java) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 48, 24, 24) }
        fun button(label: String, action: () -> Unit) = root.addView(
            Button(this).apply { text = label; setOnClickListener { action() } },
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        button("1. Permissions") { requestPermissions(arrayOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS), 1) }
        button("2. Associate (chooser)") { associate() }
        button("3. Observe all associations") { observeAll() }
        button("Stop observing and remove associations") { reset() }
        button("Refresh log") { refresh() }
        logView = TextView(this).apply { textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE }
        root.addView(ScrollView(this).apply { addView(logView) })
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        logView.text = PocLog.tail(this)
    }

    private fun log(msg: String) {
        PocLog.add(this, msg)
        refresh()
    }

    private fun associate() {
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build())
            .build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
        cdm.associate(request, mainExecutor, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) {
                log("association pending, chooser opens")
                startIntentSenderForResult(intentSender, 2, null, 0, 0, 0)
            }

            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                log("association created id=${associationInfo.id} mac=${associationInfo.deviceMacAddress}")
                observe(associationInfo)
            }

            override fun onFailure(error: CharSequence?) {
                log("association failed: $error")
            }
        })
    }

    private fun observe(info: AssociationInfo) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 36) {
                cdm.startObservingDevicePresence(
                    ObservingDevicePresenceRequest.Builder().setAssociationId(info.id).build())
            } else {
                @Suppress("DEPRECATION")
                cdm.startObservingDevicePresence(info.deviceMacAddress.toString())
            }
            log("observing id=${info.id}")
        } catch (e: Exception) {
            log("observe failed id=${info.id}: $e")
        }
    }

    private fun observeAll() {
        val list = cdm.myAssociations
        log("associations: ${list.size}")
        list.forEach { observe(it) }
    }

    private fun reset() {
        cdm.myAssociations.forEach {
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= 36) {
                    cdm.stopObservingDevicePresence(
                        ObservingDevicePresenceRequest.Builder().setAssociationId(it.id).build())
                }
            }
            cdm.disassociate(it.id)
        }
        log("associations removed")
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("7a1c0001-5b2e-4c1a-9d3f-0a1b2c3d4e5f")
    }
}
