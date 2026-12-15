package webasto.logbook

import webasto.protocol.Trip
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// Mirrors tripCsvFile() in pwa/app.js and tripsCsv() in pwa/util.js: BOM, German header, semicolon, CRLF, no final
// line break, ISO 8601 UTC times with milliseconds, empty cell = unknown. The PWA header is German in every language,
// has no decimal values and no local time, so zone and german do not change the output.
object TripCsv {
    private val HEADER = listOf("Abfahrt", "Ankunft", "km_Start", "km_Ende", "km", "Start_Zuhause", "Ziel_Zuhause")
    private val ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    @Suppress("UNUSED_PARAMETER")
    fun format(trips: List<Trip>, zone: ZoneId = ZoneId.systemDefault(), german: Boolean = true): String {
        val rows = mutableListOf(HEADER.joinToString(";"))
        for (t in trips) {
            rows.add(
                listOf(
                    time(t.startMs), time(t.endMs),
                    t.startKm?.toString() ?: "", t.endKm?.toString() ?: "", t.km?.toString() ?: "",
                    if (t.startHome) "1" else "0", if (t.endHome) "1" else "0",
                ).joinToString(";") { cell(it) },
            )
        }
        return "﻿" + rows.joinToString("\r\n")
    }

    // JS treats 0 as falsy, so a time of 0 is an empty cell there too.
    private fun time(ms: Long?): String = if (ms == null || ms == 0L) "" else ISO.format(Instant.ofEpochMilli(ms))

    private fun cell(v: String): String = if (v.any { it == ';' || it == '"' || it == '\n' }) "\"" + v.replace("\"", "\"\"") + "\"" else v
}
