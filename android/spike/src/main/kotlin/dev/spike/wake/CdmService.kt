package dev.spike.wake

import android.bluetooth.BluetoothManager
import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.content.Intent
import android.os.SystemClock

// The system binds this service on a presence event of the associated receiver, also with the app process dead.
// It must start LinkService from the background with the scan PendingIntent stopped; that is what mode cdm tests.
class CdmService : CompanionDeviceService() {
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        if (event.event == DevicePresenceEvent.EVENT_BLE_APPEARED) {
            appeared(null)
        } else {
            SpikeLog.add(this, "CDM_EVENT type=${event.event} id=${event.associationId}")
        }
    }

    @Deprecated("API 36 replaces it with onDevicePresenceEvent")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        appeared(associationInfo.deviceMacAddress?.toString()?.uppercase())
    }

    @Deprecated("API 33 replaces it with the AssociationInfo overload")
    override fun onDeviceAppeared(address: String) {
        appeared(address.uppercase())
    }

    private fun appeared(eventAddr: String?) {
        val t0 = SystemClock.elapsedRealtime()
        synchronized(CdmService::class.java) {
            if (t0 - lastAppeared < DEDUP_MS) {
                SpikeLog.add(this, "CDM_DUP t=$t0")
                return
            }
            lastAppeared = t0
        }
        val addr = Store.assocAddr(this) ?: eventAddr
        SpikeLog.add(this, "WAKE t=$t0 mode=cdm mac=$addr")
        if (addr == null) return
        if (Store.key(this) == null) {
            SpikeLog.add(this, "FAIL key missing")
            return
        }
        if (!Link.gate.compareAndSet(false, true)) {
            SpikeLog.add(this, "IGNORED link running")
            return
        }
        try {
            val device = getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(addr)
            startForegroundService(
                Intent(this, LinkService::class.java).putExtra("device", device).putExtra("t0", t0)
            )
        } catch (e: Exception) {
            Link.gate.set(false)
            SpikeLog.add(this, "FGS_DENIED ${e.javaClass.name}: ${e.message}")
        }
    }

    companion object {
        // The system repeats the presence report for about 10 s; the overloads can also both fire for one event.
        private const val DEDUP_MS = 10_000L
        private var lastAppeared = -DEDUP_MS
    }
}
