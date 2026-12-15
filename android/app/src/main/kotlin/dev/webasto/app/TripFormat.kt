package dev.webasto.app

import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import webasto.protocol.Trip

// Trip rows as in renderTrips() of pwa/app.js, with "bis" where the PWA has an en dash.
class TripFormat(private val zone: ZoneId = ZoneId.systemDefault(), private val locale: Locale = Locale.GERMANY) {
    private val day = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm", locale).withZone(zone)
    private val clock = DateTimeFormatter.ofPattern("HH:mm", locale).withZone(zone)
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
}
