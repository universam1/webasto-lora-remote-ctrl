package dev.webasto.app

import android.content.Context

enum class UnitRole { RECEIVER, SENDER, LIGHT }

// The CDM associations: the receiver (keys "id" and "address", unchanged) and optionally the sender ("senderId",
// "senderAddress") and the light ("lightId", "lightAddress"). Only the receiver starts visits. Shared preferences are excluded by the backup rules: an
// association does not survive a restore.
object Assoc {
    private fun prefs(c: Context) = c.getSharedPreferences("assoc", Context.MODE_PRIVATE)

    fun id(c: Context): Int = prefs(c).getInt("id", -1)

    fun address(c: Context): String? = prefs(c).getString("address", null)

    fun save(c: Context, id: Int, address: String) {
        prefs(c).edit().putInt("id", id).putString("address", address.uppercase()).commit()
    }

    fun clear(c: Context) {
        prefs(c).edit().remove("id").remove("address").commit()
    }

    fun senderId(c: Context): Int = prefs(c).getInt("senderId", -1)

    fun senderAddress(c: Context): String? = prefs(c).getString("senderAddress", null)

    fun saveSender(c: Context, id: Int, address: String) {
        prefs(c).edit().putInt("senderId", id).putString("senderAddress", address.uppercase()).commit()
    }

    fun clearSender(c: Context) {
        prefs(c).edit().remove("senderId").remove("senderAddress").commit()
    }

    fun lightId(c: Context): Int = prefs(c).getInt("lightId", -1)

    fun lightAddress(c: Context): String? = prefs(c).getString("lightAddress", null)

    fun saveLight(c: Context, id: Int, address: String) {
        prefs(c).edit().putInt("lightId", id).putString("lightAddress", address.uppercase()).commit()
    }

    fun clearLight(c: Context) {
        prefs(c).edit().remove("lightId").remove("lightAddress").commit()
    }

    fun addressOf(c: Context, role: UnitRole): String? = when (role) {
        UnitRole.RECEIVER -> address(c)
        UnitRole.SENDER -> senderAddress(c)
        UnitRole.LIGHT -> lightAddress(c)
    }
}
