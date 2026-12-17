package webasto.logbook

import webasto.protocol.Trip

// What the phone knows at the moment of a trip download: the time, whether it is on the home WiFi, and the ignition
// of the receiver's Status (null when unknown).
class HomeContext(val nowMs: Long, val onHome: Boolean, val ignitionOn: Boolean?)

class HomeMarked(val trips: List<Trip>, val changed: Int)

// The app decides the trip flags start_home and end_home, because the receiver has no home network. Only trips that are
// seen within the window around the moment the phone is on the home network get a flag; a trip that nobody saw in time
// stays unflagged. Flags are only ever set here (TripMerge keeps stored ones), never cleared.
object HomeFlags {
    const val DEFAULT_SSID = ""
    const val WINDOW_MS = 5L * 60_000L

    // A device clock that runs ahead of the phone puts the trip times in the phone's future by up to this much.
    const val CLOCK_AHEAD_MS = 90_000L

    // End: only the newest closed trip with an arrival time inside the window, when it has no end flag yet.
    // Start: only the newest trip, when it is open, started inside the window, has no start flag and the ignition is on.
    fun mark(trips: List<Trip>, home: HomeContext?, windowMs: Long = WINDOW_MS): HomeMarked {
        if (home == null || !home.onHome) return HomeMarked(trips, 0)
        val newest = trips.filter { it.startMs != null }.maxWithOrNull(compareBy<Trip> { it.startMs }.thenBy { it.id })
        val newestClosed = trips.filter { endsRecently(it, home.nowMs, windowMs) }
            .maxWithOrNull(compareBy<Trip> { it.startMs ?: Long.MIN_VALUE }.thenBy { it.id })
        var changed = 0
        val out = trips.map { t ->
            val end = !t.endHome && t === newestClosed
            val start = !t.startHome && t === newest && t.open && home.ignitionOn == true && startsRecently(t, home.nowMs, windowMs)
            if (end || start) {
                changed++
                t.withHome(t.startHome || start, t.endHome || end)
            } else t
        }
        return HomeMarked(out, changed)
    }

    // A visit that starts with the ignition already off is an arrival when the newest closed trip ended inside the window.
    fun arrivedRecently(trips: List<Trip>, nowMs: Long, windowMs: Long = WINDOW_MS): Boolean {
        val newest = trips.filter { endsRecently(it, nowMs, windowMs) }.maxWithOrNull(compareBy<Trip> { it.startMs ?: Long.MIN_VALUE }.thenBy { it.id })
        return newest != null
    }

    private fun endsRecently(t: Trip, nowMs: Long, windowMs: Long): Boolean {
        val e = t.endMs ?: return false
        return !t.open && (nowMs - e) in -CLOCK_AHEAD_MS..windowMs
    }

    private fun startsRecently(t: Trip, nowMs: Long, windowMs: Long): Boolean {
        val s = t.startMs ?: return false
        return (nowMs - s) in -CLOCK_AHEAD_MS..windowMs
    }

    // The SSID as Android reports it: in quotes, or "<unknown ssid>" when the system hides it. Null when unusable.
    fun cleanSsid(raw: String?): String? {
        val s = raw?.trim()?.removeSurrounding("\"") ?: return null
        return s.takeIf { it.isNotEmpty() && it != "<unknown ssid>" && it != "0x" }
    }

    // An empty configured name turns the feature off. SSIDs are case sensitive.
    fun matches(configured: String, current: String?): Boolean {
        val c = configured.trim()
        return c.isNotEmpty() && current != null && current == c
    }
}
