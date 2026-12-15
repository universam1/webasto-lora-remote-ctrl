package webasto.logbook

// Presence reports arrive about every 10 s while the beacon is on; a gap of gapMs or more ends the visit.
class VisitPolicy(private val gapMs: Long = 120_000L) {
    private var lastMs: Long? = null

    fun onSighting(nowMs: Long): Boolean {
        val last = lastMs
        lastMs = nowMs
        return last == null || nowMs - last >= gapMs
    }
}
