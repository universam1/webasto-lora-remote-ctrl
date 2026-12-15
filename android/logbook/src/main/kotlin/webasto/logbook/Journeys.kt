package webasto.logbook

import webasto.protocol.Trip

// One journey: consecutive dated trips with a short pause between them, as the Home Assistant logbook wrote them.
class Journey(
    val startMs: Long, val endMs: Long,
    val startKm: Int?, val endKm: Int?, val km: Int?,
    val startHome: Boolean, val endHome: Boolean,
    val trips: Int,
) {
    // The row id of the logbook table: the start in epoch seconds.
    val id: Long get() = startMs / 1000
}

object Journeys {
    const val DEFAULT_GAP_MS = 30L * 60_000L

    // Trips are joined when the pause is shorter than gapMs and neither the arrival of the earlier nor the departure of
    // the later is at home. Open and undated trips, and trips without an arrival time, are left out. Input in any order.
    fun merge(trips: List<Trip>, gapMs: Long = DEFAULT_GAP_MS): List<Journey> {
        val usable = trips
            .filter { val s = it.startMs; val e = it.endMs; !it.open && s != null && e != null && e >= s }
            .sortedBy { it.startMs }
        val out = mutableListOf<Journey>()
        var group = mutableListOf<Trip>()
        for (t in usable) {
            val last = group.lastOrNull()
            if (last != null && !joins(last, t, gapMs)) {
                out.add(build(group))
                group = mutableListOf()
            }
            group.add(t)
        }
        if (group.isNotEmpty()) out.add(build(group))
        return out
    }

    // A journey is final when the car is at home or the pause has outlasted gapMs, so no later trip can join it.
    fun final(j: Journey, nowMs: Long, gapMs: Long = DEFAULT_GAP_MS): Boolean = j.endHome || nowMs - j.endMs >= gapMs

    // The journeys that can be delivered: final, and no dated open trip started within gapMs after the end (it
    // would join once it is closed, and the journey id would then already be taken).
    fun finals(trips: List<Trip>, nowMs: Long, gapMs: Long = DEFAULT_GAP_MS): List<Journey> {
        val open = trips.filter { it.open && !it.startHome }.mapNotNull { it.startMs }
        return merge(trips, gapMs).filter { j ->
            final(j, nowMs, gapMs) && (j.endHome || open.none { o -> o >= j.startMs && o - j.endMs < gapMs })
        }
    }

    private fun joins(a: Trip, b: Trip, gapMs: Long): Boolean =
        !a.endHome && !b.startHome && b.startMs!! - a.endMs!! < gapMs

    private fun build(g: List<Trip>): Journey {
        val first = g.first()
        val last = g.last()
        val s = first.startKm
        val e = last.endKm
        val km = if (s != null && e != null && e >= s) e - s else g.sumOf { it.km ?: 0 }.takeIf { it > 0 }
        return Journey(first.startMs!!, last.endMs!!, s, e, km, first.startHome, last.endHome, g.size)
    }
}
