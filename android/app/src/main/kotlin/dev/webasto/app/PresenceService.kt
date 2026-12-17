package dev.webasto.app

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.content.Intent
import androidx.annotation.RequiresApi
import kotlin.concurrent.thread

// The system binds this service on a presence event of the associated receiver, also with the app process dead.
// The first sighting of a visit starts VisitService; the later ones only extend the visit in VisitPolicy.
class PresenceService : CompanionDeviceService() {
    @RequiresApi(36)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        if (event.event == DevicePresenceEvent.EVENT_BLE_APPEARED) {
            sighting()
        } else {
            AppLog.add(this, "PRESENCE type=${event.event} id=${event.associationId}")
        }
    }

    @Deprecated("API 36 replaces it with onDevicePresenceEvent")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        sighting()
    }

    @Deprecated("API 33 replaces it with the AssociationInfo overload")
    override fun onDeviceAppeared(address: String) {
        sighting()
    }

    private fun sighting() {
        val address = Assoc.address(this)
        if (address == null) {
            AppLog.add(this, "SIGHTING without association")
            return
        }
        if (!App.newVisit()) return
        AppLog.add(this, "VISIT_START $address")
        if (!VisitService.running.compareAndSet(false, true)) {
            AppLog.add(this, "VISIT_SKIPPED visit running")
            return
        }
        try {
            startForegroundService(Intent(this, VisitService::class.java).putExtra(VisitService.EXTRA_ADDRESS, address))
        } catch (e: Exception) {
            VisitService.running.set(false)
            AppLog.add(this, "FGS_DENIED ${e.javaClass.simpleName}: ${e.message}")
            val store = RoomStore(AppDb.get(this).log(), HomeSource.of(this))
            thread { store.addVisit(Visit(address, System.currentTimeMillis(), null, null, false, Texts.FGS_DENIED)) }
        }
    }
}
