package webasto.logbook

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// The row of the Nextcloud Tables logbook, with the value types of the Home Assistant automation it replaces. The nine
// columns in table order: id (start, epoch s), start and end as "yyyy-MM-dd HH:mm" (phone time zone), odometer at
// start and end, km, start and arrival at home as "true" or "false", constant "false". The ids of the columns come from
// the table; by default 1 to 9. Unknown numbers are left out.
object JourneyRow {
    private val FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    const val COLUMNS = 9

    fun json(j: Journey, zone: ZoneId, ids: List<Long> = (1L..COLUMNS).toList()): String {
        require(ids.size == COLUMNS) { "need $COLUMNS column ids" }
        fun text(ms: Long) = FORMAT.withZone(zone).format(Instant.ofEpochMilli(ms))
        val cells = mutableListOf<String>()
        cells.add("\"${ids[0]}\":${j.id}")
        cells.add("\"${ids[1]}\":\"${text(j.startMs)}\"")
        cells.add("\"${ids[2]}\":\"${text(j.endMs)}\"")
        j.startKm?.let { cells.add("\"${ids[3]}\":$it") }
        j.endKm?.let { cells.add("\"${ids[4]}\":$it") }
        j.km?.let { cells.add("\"${ids[5]}\":$it") }
        cells.add("\"${ids[6]}\":\"${j.startHome}\"")
        cells.add("\"${ids[7]}\":\"${j.endHome}\"")
        cells.add("\"${ids[8]}\":\"false\"")
        return "{\"data\":{${cells.joinToString(",")}}}"
    }
}
