package dev.spike.wake

import android.content.Context

// App-private settings: the derived key K (hex) and the connect mode (rx or fgs).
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

    fun mode(c: Context): String = prefs(c).getString("mode", "rx") ?: "rx"
}
