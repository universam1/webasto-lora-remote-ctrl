package dev.webasto.app

import android.content.Context
import java.text.DecimalFormatSymbols
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

// Numbers, clock times and ages of the live screens (fmtNum, nf, U.clock, agoText, hm and formatDuration of the PWA).
// The decimal separator follows the language of the strings: comma for German, point for English.
class LiveFormat(
    private val locale: Locale = Locale.GERMANY,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val hour12: Boolean = false,
) {
    private val symbols = DecimalFormatSymbols.getInstance(locale)
    private val grouping = NumberFormat.getIntegerInstance(locale)
    private val clock24 = DateTimeFormatter.ofPattern("HH:mm", locale).withZone(zone)

    // Unknown values read "-".
    fun num(v: Double?, digits: Int = 1): String {
        if (v == null || v.isNaN() || v.isInfinite()) return NONE
        return String.format(locale, "%.${digits}f", v)
    }

    fun int(n: Number): String = grouping.format(n)

    // +1,5 or -0,3 with a real minus sign, for the charge current.
    fun signed(v: Double): String = (if (v > 0) "+" else "") + num(v, 1).replace('-', '−')

    fun clock(ms: Long): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        if (!hour12) return clock24.format(t)
        val h = t.hour
        return "${if (h % 12 == 0) 12 else h % 12}:${"%02d".format(t.minute)} ${if (h < 12) "AM" else "PM"}"
    }

    fun ago(ms: Long?): Phrase {
        if (ms == null) return phrase(R.string.age_none)
        val s = (maxOf(0L, ms) / 1000.0).roundToInt()
        if (s < 60) return phrase(R.string.ago_s, s)
        val m = s / 60
        if (m < 60) return phrase(R.string.ago_min, m)
        return phrase(R.string.ago_h, m / 60)
    }

    // h:mm for the ring.
    fun hm(min: Int): String {
        val m = maxOf(0, min)
        return "${m / 60}:${"%02d".format(m % 60)}"
    }

    // formatDuration: "45 min", "2 h 0 min".
    fun duration(min: Int): Phrase {
        val m = maxOf(0, min)
        return if (m / 60 == 0) phrase(R.string.dur_min, m % 60) else phrase(R.string.dur_h_min, m / 60, m % 60)
    }

    val decimal: Char get() = symbols.decimalSeparator

    companion object {
        const val NONE = "-"

        // English resources for an English device, German for everything else.
        fun of(ctx: Context): LiveFormat {
            val loc = ctx.resources.configuration.locales[0]
            val l = if (loc.language == "en") Locale.US else Locale.GERMANY
            return LiveFormat(l, ZoneId.systemDefault(), !android.text.format.DateFormat.is24HourFormat(ctx))
        }
    }
}
