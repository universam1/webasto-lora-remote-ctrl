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
import java.util.regex.Pattern
import webasto.protocol.Proto

// Companion Device Manager calls: the chooser request, the stored associations and presence observing.
// The receiver association is the one the visits use. The sender and light associations are only stored addresses:
// they are never observed, so they never start a visit.
object Pairing {
    private fun cdm(c: Context) = c.getSystemService(CompanionDeviceManager::class.java)

    // The unit's role is in its BLE name (lib/webasto_core/ble_name.h).
    fun namePattern(role: UnitRole): Pattern {
        val tag = when (role) {
            UnitRole.RECEIVER -> "RX"
            UnitRole.SENDER -> "TX"
            UnitRole.LIGHT -> "LT"
        }
        return Pattern.compile("Webasto-$tag-[0-9A-F]{4}")
    }

    // The chooser lists devices that advertise the service UUID and carry the name of the role.
    fun request(role: UnitRole): AssociationRequest {
        val filter = BluetoothLeDeviceFilter.Builder()
            .setNamePattern(namePattern(role))
            .setScanFilter(ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID.fromString(Proto.SERVICE_UUID))).build())
            .build()
        return AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
    }

    // The associations of the receiver role: all that the system holds except the stored sender and light ones.
    fun associations(c: Context): List<AssociationInfo> {
        val others = setOf(Assoc.senderId(c), Assoc.lightId(c))
        return cdm(c).myAssociations.filter { it.id !in others }
    }

    // The receiver association the app stored, if the system still has it.
    fun current(c: Context): AssociationInfo? {
        val id = Assoc.id(c)
        return associations(c).firstOrNull { it.id == id }
    }

    fun currentOf(c: Context, role: UnitRole): AssociationInfo? {
        if (role == UnitRole.RECEIVER) return current(c)
        val id = if (role == UnitRole.SENDER) Assoc.senderId(c) else Assoc.lightId(c)
        return cdm(c).myAssociations.firstOrNull { it.id == id }
    }

    fun address(info: AssociationInfo): String? = info.deviceMacAddress?.toString()?.uppercase()

    fun store(c: Context, info: AssociationInfo) {
        // A device that had another role and is now picked as receiver changes its role.
        if (Assoc.senderId(c) == info.id) Assoc.clearSender(c)
        if (Assoc.lightId(c) == info.id) Assoc.clearLight(c)
        address(info)?.let { Assoc.save(c, info.id, it) }
    }

    // Sender or light. False when the device has another role already (the chooser lists associated devices again).
    fun storeOther(c: Context, role: UnitRole, info: AssociationInfo): Boolean {
        val address = address(info) ?: return false
        val taken = UnitRole.entries.filter { it != role }.any { Assoc.addressOf(c, it) == address }
        if (info.id == Assoc.id(c) || taken) return false
        if (role == UnitRole.SENDER) Assoc.saveSender(c, info.id, address) else Assoc.saveLight(c, info.id, address)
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
        when (info.id) {
            Assoc.senderId(c) -> Assoc.clearSender(c)
            Assoc.lightId(c) -> Assoc.clearLight(c)
            else -> Assoc.clear(c)
        }
    }
}
