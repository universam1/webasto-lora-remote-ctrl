package dev.poc.presence

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent

/** The system binds this service when the associated beacon appears or disappears, also with the app process dead. */
class PresenceService : CompanionDeviceService() {
    override fun onCreate() {
        super.onCreate()
        PocLog.add(this, "service onCreate")
    }

    @Deprecated("API 36 replaces it with onDevicePresenceEvent")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        PocLog.add(this, "onDeviceAppeared id=${associationInfo.id}")
    }

    @Deprecated("API 36 replaces it with onDevicePresenceEvent")
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        PocLog.add(this, "onDeviceDisappeared id=${associationInfo.id}")
    }

    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        PocLog.add(this, "onDevicePresenceEvent event=${event.event} id=${event.associationId}")
    }
}
