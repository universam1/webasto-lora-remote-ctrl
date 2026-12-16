package dev.webasto.app

import android.content.Context

enum class UnitRole { RECEIVER, SENDER }

// The CDM associations: the receiver (keys "id" and "address", unchanged) and optionally the sender ("senderId",
// "senderAddress"). Only the receiver starts visits. Shared preferences are excluded by the backup rules: an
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

    fun addressOf(c: Context, role: UnitRole): String? = if (role == UnitRole.RECEIVER) address(c) else senderAddress(c)
}
