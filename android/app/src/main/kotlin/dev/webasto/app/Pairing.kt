package dev.webasto.app

import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.bluetooth.le.ScanFilter
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import java.util.UUID
import webasto.protocol.Proto

// Companion Device Manager calls: the chooser request, the stored association and presence observing.
object Pairing {
    private fun cdm(c: Context) = c.getSystemService(CompanionDeviceManager::class.java)

    // The chooser lists devices that advertise the receiver service UUID.
    fun request(): AssociationRequest {
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID.fromString(Proto.SERVICE_UUID))).build())
            .build()
        return AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
    }

    fun associations(c: Context): List<AssociationInfo> = cdm(c).myAssociations

    // The association the app stored, if the system still has it.
    fun current(c: Context): AssociationInfo? {
        val id = Assoc.id(c)
        return associations(c).firstOrNull { it.id == id }
    }

    fun address(info: AssociationInfo): String? = info.deviceMacAddress?.toString()?.uppercase()

    fun store(c: Context, info: AssociationInfo) {
        address(info)?.let { Assoc.save(c, info.id, it) }
    }

    // API 36 observes by association id; the string variant is deprecated there and the only one before.
    @Suppress("DEPRECATION")
    fun observe(c: Context, info: AssociationInfo) {
        if (Build.VERSION.SDK_INT >= 36) {
            cdm(c).startObservingDevicePresence(ObservingDevicePresenceRequest.Builder().setAssociationId(info.id).build())
        } else {
            cdm(c).startObservingDevicePresence(info.deviceMacAddress.toString())
        }
    }

    fun forget(c: Context, info: AssociationInfo) {
        cdm(c).disassociate(info.id)
        Assoc.clear(c)
    }
}
