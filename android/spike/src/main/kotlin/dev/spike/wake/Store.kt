package dev.spike.wake

import android.content.Context

// App-private settings: the derived key K (hex) and the connect mode (rx, fgs or cdm) and the CDM association (id and receiver address).
object Store {
    private fun prefs(c: Context) = c.getSharedPreferences("spike", Context.MODE_PRIVATE)

    fun save(c: Context, keyHex: String?, mode: String?) {
        prefs(c).edit().apply {
            if (keyHex != null) putString("key", keyHex)
            if (mode != null) putString("mode", mode)
        }.commit()
    }

    fun key(c: Context): ByteArray? {
        val h = prefs(c).getString("key", null) ?: return null
        if (!Regex("[0-9a-fA-F]{64}").matches(h)) return null
        return ByteArray(32) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun saveAssoc(c: Context, id: Int, addr: String) {
        prefs(c).edit().putInt("assocId", id).putString("assocAddr", addr).commit()
    }

    fun assocId(c: Context): Int = prefs(c).getInt("assocId", -1)

    fun assocAddr(c: Context): String? = prefs(c).getString("assocAddr", null)

    fun clearAssoc(c: Context) {
        prefs(c).edit().remove("assocId").remove("assocAddr").commit()
    }

    fun mode(c: Context): String = prefs(c).getString("mode", "rx") ?: "rx"
}
