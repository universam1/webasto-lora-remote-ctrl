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

// Companion Device Manager calls: the chooser request, the stored associations and presence observing.
// The receiver association is the one the visits use. The sender association (second role) is only a stored address:
// it is never observed, so it never starts a visit.
object Pairing {
    private fun cdm(c: Context) = c.getSystemService(CompanionDeviceManager::class.java)

    // The chooser lists devices that advertise the service UUID, receiver and sender alike (the name labels them).
    fun request(): AssociationRequest {
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID.fromString(Proto.SERVICE_UUID))).build())
            .build()
        return AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
    }

    // The associations of the receiver role: all that the system holds except the stored sender association.
    fun associations(c: Context): List<AssociationInfo> {
        val sender = Assoc.senderId(c)
        return cdm(c).myAssociations.filter { it.id != sender }
    }

    // The receiver association the app stored, if the system still has it.
    fun current(c: Context): AssociationInfo? {
        val id = Assoc.id(c)
        return associations(c).firstOrNull { it.id == id }
    }

    // The sender association the app stored, if the system still has it.
    fun currentSender(c: Context): AssociationInfo? {
        val id = Assoc.senderId(c)
        return cdm(c).myAssociations.firstOrNull { it.id == id }
    }

    fun currentOf(c: Context, role: UnitRole): AssociationInfo? = if (role == UnitRole.RECEIVER) current(c) else currentSender(c)

    fun address(info: AssociationInfo): String? = info.deviceMacAddress?.toString()?.uppercase()

    fun store(c: Context, info: AssociationInfo) {
        // A device that was the sender and is now picked as receiver changes its role.
        if (Assoc.senderId(c) == info.id) Assoc.clearSender(c)
        address(info)?.let { Assoc.save(c, info.id, it) }
    }

    // False when the device is the receiver already (the chooser lists associated devices again).
    fun storeSender(c: Context, info: AssociationInfo): Boolean {
        val address = address(info) ?: return false
        if (info.id == Assoc.id(c) || address == Assoc.address(c)) return false
        Assoc.saveSender(c, info.id, address)
        return true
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

    // Removes the association and the stored entry of the role it belongs to.
    fun forget(c: Context, info: AssociationInfo) {
        cdm(c).disassociate(info.id)
        if (info.id == Assoc.senderId(c)) Assoc.clearSender(c) else Assoc.clear(c)
    }
}
