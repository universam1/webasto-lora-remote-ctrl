package webasto.logbook

import webasto.protocol.Trip

// Phone-side trip store for one receiver. The receiver lists only its newest 128 trips and numbers them with a u32 id
// that restarts after an erase, so the id alone does not identify a trip once both copies are dated.
object TripMerge {
    fun merge(existing: List<Trip>, incoming: List<Trip>): List<Trip> {
        val out = existing.toMutableList()
        for (inc in incoming) {
            val i = match(out, inc)
            if (i < 0) out.add(inc) else out[i] = combine(out[i], inc)
        }
        return out.sortedWith(compareBy<Trip> { it.id }.thenBy(nullsFirst()) { it.startMs })
    }

    private fun match(list: List<Trip>, inc: Trip): Int {
        val same = list.indices.filter { list[it].id == inc.id }
        if (same.isEmpty()) return -1
        if (inc.dated) {
            same.firstOrNull { list[it].dated && list[it].startMs == inc.startMs }?.let { return it }
            return same.firstOrNull { !list[it].dated } ?: -1
        }
        // An undated copy cannot tell which stored trip it is: take the newest one.
        return same.maxWithOrNull(compareBy(nullsFirst()) { list[it].startMs }) ?: -1
    }

    private fun combine(stored: Trip, inc: Trip): Trip {
        // The home flags are decided on the phone (HomeFlags) and the receiver sends them false: a flag once stored stays.
        val startHome = stored.startHome || inc.startHome
        val endHome = stored.endHome || inc.endHome
        if (inc.dated || !stored.dated) return inc.withHome(startHome, endHome)
        return Trip(
            id = inc.id, startKm = inc.startKm, endKm = inc.endKm,
            dated = true, open = inc.open, guess = inc.guess, startHome = startHome, endHome = endHome,
            startMs = stored.startMs, endMs = stored.endMs, km = inc.km,
        )
    }
}
