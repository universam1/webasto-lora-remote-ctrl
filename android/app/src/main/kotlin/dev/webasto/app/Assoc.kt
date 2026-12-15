package dev.webasto.app

import android.content.Context

// The CDM association (id and receiver address). It stays in shared preferences, which the backup rules exclude:
// an association does not survive a restore.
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
}
