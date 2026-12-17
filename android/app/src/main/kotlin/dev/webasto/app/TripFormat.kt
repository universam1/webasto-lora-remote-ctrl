package dev.webasto.app

import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import webasto.protocol.Trip

// Trip rows, with "bis" between the times of a trip.
class TripFormat(private val zone: ZoneId = ZoneId.systemDefault(), private val locale: Locale = Locale.GERMANY) {
    private val day = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm", locale).withZone(zone)
    private val clock = DateTimeFormatter.ofPattern("HH:mm", locale).withZone(zone)
    private val heading = DateTimeFormatter.ofPattern("EEEE, d. MMMM yyyy", locale).withZone(zone)
    private val nf = NumberFormat.getIntegerInstance(locale)

    fun number(n: Number) = nf.format(n)

    private fun dayTime(ms: Long?) = if (ms == null) Texts.UNKNOWN_TIME else day.format(Instant.ofEpochMilli(ms))

    fun title(t: Trip): String = when {
        t.open -> Texts.onTheRoad(dayTime(t.startMs))
        t.dated -> dayTime(t.startMs) + " bis " + (t.endMs?.let { clock.format(Instant.ofEpochMilli(it)) } ?: "?")
        else -> Texts.UNKNOWN_TIME
    }

    fun distance(t: Trip): String = t.km?.let { "${number(it)} km" } ?: "?"

    fun detail(t: Trip): String {
        val range = "${t.startKm?.let(::number) ?: "?"} → ${t.endKm?.let(::number) ?: "?"} km"
        val guess = if (t.guess) ", Ankunft geschätzt" else ""
        val home = when {
            t.startHome && t.endHome -> ", von und nach Hause"
            t.startHome -> ", ab Zuhause"
            t.endHome -> ", zu Hause angekommen"
            else -> ""
        }
        return range + guess + home
    }

    fun summary(trips: List<Trip>): String = Texts.tripCount(number(trips.size), number(trips.sumOf { it.km ?: 0 }))

    fun visitTime(ms: Long): String = day.format(Instant.ofEpochMilli(ms))

    // Day groups of the Fahrten tab: the key is the local date, null for a trip without a date.
    fun dayKey(t: Trip): Long? = if (!t.dated) null else t.startMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toEpochDay() }

    fun heading(t: Trip): String = if (!t.dated || t.startMs == null) Texts.UNKNOWN_TIME else heading.format(Instant.ofEpochMilli(t.startMs!!))

    fun times(t: Trip): String {
        val s = t.startMs
        return when {
            s == null || !t.dated -> Texts.UNKNOWN_TIME
            t.open -> "ab ${clock.format(Instant.ofEpochMilli(s))}, unterwegs"
            else -> clock.format(Instant.ofEpochMilli(s)) + " bis " + (t.endMs?.let { clock.format(Instant.ofEpochMilli(it)) } ?: "?")
        }
    }

    fun duration(t: Trip): String? {
        val s = t.startMs
        val e = t.endMs
        if (!t.dated || t.open || s == null || e == null || e < s) return null
        val min = (e - s) / 60_000
        return if (min < 60) "$min min" else "${min / 60} h ${min % 60} min"
    }
}
