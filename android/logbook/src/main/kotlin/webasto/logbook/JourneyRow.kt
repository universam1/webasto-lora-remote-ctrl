package webasto.logbook

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// The row of the Nextcloud Tables logbook, with the column ids and value types of the Home Assistant automation it
// replaces: 1 id (start, epoch s), 2 and 3 start and end as "yyyy-MM-dd HH:mm" (phone time zone), 4 and 5 odometer at
// start and end, 6 km, 7 and 8 start and arrival at home as "true" or "false", 9 constant "false". Unknown numbers
// are left out.
object JourneyRow {
    private val FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun json(j: Journey, zone: ZoneId): String {
        fun text(ms: Long) = FORMAT.withZone(zone).format(Instant.ofEpochMilli(ms))
        val cells = mutableListOf<String>()
        cells.add("\"1\":${j.id}")
        cells.add("\"2\":\"${text(j.startMs)}\"")
        cells.add("\"3\":\"${text(j.endMs)}\"")
        j.startKm?.let { cells.add("\"4\":$it") }
        j.endKm?.let { cells.add("\"5\":$it") }
        j.km?.let { cells.add("\"6\":$it") }
        cells.add("\"7\":\"${j.startHome}\"")
        cells.add("\"8\":\"${j.endHome}\"")
        cells.add("\"9\":\"false\"")
        return "{\"data\":{${cells.joinToString(",")}}}"
    }
}
