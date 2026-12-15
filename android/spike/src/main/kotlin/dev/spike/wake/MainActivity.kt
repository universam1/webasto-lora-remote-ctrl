package dev.spike.wake

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import java.util.UUID
import webasto.protocol.Proto

// adb: am start -n dev.spike.wake/.MainActivity --es key <64 hex> --es mode rx|fgs|cdm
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
        if (Store.mode(this) == "cdm") {
            stopScan()
            startCdm()
        } else {
            startScan()
            finish()
        }
    }

    private fun stopScan() {
        try {
            getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner?.stopScan(pendingIntent(this))
            SpikeLog.add(this, "SCAN_STOPPED")
        } catch (e: Exception) {
            SpikeLog.add(this, "SCAN_STOP_FAIL $e")
        }
    }

    // Mode cdm: the activity stays until the chooser is done. The tester taps the receiver once.
    private var assocHandled = false

    private fun startCdm() {
        if (Build.VERSION.SDK_INT < 33) {
            SpikeLog.add(this, "CDM_FAIL needs API 33, have ${Build.VERSION.SDK_INT}")
            finish()
            return
        }
        try {
            val cdm = getSystemService(CompanionDeviceManager::class.java)
            val stored = Store.assocId(this)
            val existing = cdm.myAssociations.firstOrNull { it.id == stored }
            if (existing != null) {
                SpikeLog.add(this, "CDM_ASSOC id=${existing.id} addr=${Store.assocAddr(this)} existing=true")
                observe(cdm, existing)
                finish()
                return
            }
            Store.clearAssoc(this)
            val filter = BluetoothLeDeviceFilter.Builder()
                .setScanFilter(ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID.fromString(Proto.SERVICE_UUID))).build())
                .build()
            val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
            cdm.associate(request, mainExecutor, object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) {
                    SpikeLog.add(this@MainActivity, "CDM_CHOOSER")
                    startIntentSenderForResult(intentSender, REQ_ASSOCIATE, null, 0, 0, 0)
                }

                override fun onAssociationCreated(associationInfo: AssociationInfo) = onAssociated(associationInfo)

                override fun onFailure(error: CharSequence?) {
                    SpikeLog.add(this@MainActivity, "CDM_FAIL associate $error")
                    finish()
                }
            })
        } catch (e: Exception) {
            SpikeLog.add(this, "CDM_FAIL ${e.javaClass.name}: ${e.message}")
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_ASSOCIATE) return
        val info = if (resultCode == RESULT_OK && Build.VERSION.SDK_INT >= 33)
            data?.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java) else null
        if (info != null) {
            onAssociated(info)
        } else if (resultCode != RESULT_OK) {
            SpikeLog.add(this, "CDM_FAIL chooser result=$resultCode")
            finish()
        }
        // RESULT_OK without extra: onAssociationCreated delivers the association.
    }

    // Reached from the callback and from the chooser result, whichever comes first.
    private fun onAssociated(info: AssociationInfo) {
        if (assocHandled) return
        assocHandled = true
        val addr = info.deviceMacAddress?.toString()?.uppercase()
        SpikeLog.add(this, "CDM_ASSOC id=${info.id} addr=$addr existing=false")
        if (addr != null) Store.saveAssoc(this, info.id, addr)
        observe(getSystemService(CompanionDeviceManager::class.java), info)
        finish()
    }

    private fun observe(cdm: CompanionDeviceManager, info: AssociationInfo) {
        try {
            if (Build.VERSION.SDK_INT >= 36) {
                cdm.startObservingDevicePresence(ObservingDevicePresenceRequest.Builder().setAssociationId(info.id).build())
            } else {
                @Suppress("DEPRECATION")
                cdm.startObservingDevicePresence(info.deviceMacAddress.toString())
            }
            SpikeLog.add(this, "CDM_OBSERVE_START ok id=${info.id} api=${Build.VERSION.SDK_INT}")
        } catch (e: Exception) {
            SpikeLog.add(this, "CDM_OBSERVE_START exception ${e.javaClass.name}: ${e.message}")
        }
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
        private const val REQ_ASSOCIATE = 2
        private const val ACTION = "dev.spike.wake.SCAN_RESULT"

        // Explicit and mutable: the system adds the scan result extras.
        fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 0,
            Intent(context, ScanReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
    }
}
