package webasto.logbook

enum class RideEnd { ARRIVED, SSID_TIMEOUT, LINK_LOST, CAP, DISABLED, DOWNLOAD_FAILED, SCREEN_COVERS, ERROR }

sealed interface RideAction {
    // Nothing to do now; ask again in about a second.
    object Hold : RideAction

    // Download the trips; then report downloaded().
    object Download : RideAction

    // Merge the trips with a fresh read of the SSID; then report evaluated().
    object Evaluate : RideAction
    class End(val reason: RideEnd) : RideAction
}

// The ride-along of a visit: the phone keeps the link while the ignition is on. When it goes off the trips are
// downloaded again and the home flags are evaluated, with the SSID read retried while the phone has not joined the
// home WLAN yet. Pure: the caller feeds the time and the state of the link and does what next() says.
// Phases: HOLD (ignition on), OFF (ignition off, waiting for the trip to close, then the download), EVAL (SSID retry), DONE.
class RidePolicy(
    private val startMs: Long,
    private val capMs: Long = CAP_MS,
    private val settleMs: Long = SETTLE_MS,
    private val retryMs: Long = RETRY_MS,
    private val ssidWaitMs: Long = SSID_WAIT_MS,
    // The visit began with the ignition already off (the beacon after ignition off): the final download is due at once.
    startOff: Boolean = false,
) {
    enum class Phase { HOLD, OFF, EVAL, DONE }

    var phase = Phase.HOLD
        private set
    private var end: RideEnd? = null
    private var downloadAt = startMs
    private var downloads = 0
    private var evalStartMs = 0L
    private var evalAt = 0L
    // Start of the current outage (link down or heartbeat stale), -1 while the link is fine.
    private var lostSinceMs = -1L

    init { if (startOff) phase = Phase.OFF }

    // ignitionOn: the newest Status (the last one seen when the link is down). statusAgeMs: its age. linkUp: the
    // connection state of the session. linkGaveUp: the session ends for good (it reconnects by itself otherwise).
    // The link counts as lost when it is down or the heartbeat (every 5 s) has been missing for STALE_MS. While the
    // ignition was last seen on, a lost link only holds: the session reconnects and the Status then tells whether the
    // trip is over. Without ignition on, or when the session gave up, a lost link ends the ride.
    // The link is not needed in EVAL: the trips are already here.
    fun next(nowMs: Long, linkUp: Boolean, ignitionOn: Boolean?, statusAgeMs: Long, enabled: Boolean, linkGaveUp: Boolean = false): RideAction {
        end?.let { return RideAction.End(it) }
        if (!enabled) return finish(RideEnd.DISABLED)
        if (phase != Phase.EVAL) {
            val lost = !linkUp || statusAgeMs > STALE_MS
            val reconnects = phase == Phase.HOLD && ignitionOn == true
            if (!lost) lostSinceMs = -1 else if (lostSinceMs < 0) lostSinceMs = nowMs
            if (linkGaveUp || (lost && !reconnects)) return finish(RideEnd.LINK_LOST)
            // One outage may last OUTAGE_MS; the receiver sleeps shortly after ignition off anyway.
            if (lost && nowMs - lostSinceMs >= OUTAGE_MS) return finish(RideEnd.LINK_LOST)
        }
        when (phase) {
            Phase.HOLD -> {
                if (nowMs - startMs >= capMs) return finish(RideEnd.CAP)
                if (ignitionOn == false) {
                    phase = Phase.OFF
                    downloadAt = nowMs + settleMs
                    downloads = 0
                    return if (settleMs <= 0) RideAction.Download else RideAction.Hold
                }
            }
            Phase.OFF -> {
                if (ignitionOn == true) { phase = Phase.HOLD; return RideAction.Hold }
                if (nowMs >= downloadAt) return RideAction.Download
            }
            Phase.EVAL -> {
                if (ignitionOn == true) { phase = Phase.HOLD; return RideAction.Hold }
                if (nowMs >= evalAt) return RideAction.Evaluate
            }
            Phase.DONE -> return RideAction.End(end ?: RideEnd.ERROR)
        }
        return RideAction.Hold
    }

    // The trips arrived. newestOpen: the newest trip is still open (the receiver closes it 2 s after ignition off), so
    // the download is repeated a few times before the evaluation starts.
    fun downloaded(nowMs: Long, newestOpen: Boolean) {
        if (phase != Phase.OFF) return
        if (newestOpen && ++downloads <= MAX_REPEATS) {
            downloadAt = nowMs + REPEAT_MS
            return
        }
        phase = Phase.EVAL
        evalStartMs = nowMs
        evalAt = nowMs
    }

    // The evaluation ran. retry: the SSID was none or unknown, so the phone may not have joined the WLAN yet.
    fun evaluated(nowMs: Long, retry: Boolean) {
        if (phase != Phase.EVAL) return
        if (!retry) { finish(RideEnd.ARRIVED); return }
        if (nowMs + retryMs > evalStartMs + ssidWaitMs) { finish(RideEnd.SSID_TIMEOUT); return }
        evalAt = nowMs + retryMs
    }

    fun abort(reason: RideEnd) { if (end == null) finish(reason) }

    private fun finish(reason: RideEnd): RideAction {
        end = reason
        phase = Phase.DONE
        return RideAction.End(reason)
    }

    companion object {
        const val CAP_MS = 6L * 3_600_000L
        // Ignition off to download: the receiver ends the trip after 2 s without ignition.
        const val SETTLE_MS = 5_000L
        const val REPEAT_MS = 3_000L
        const val MAX_REPEATS = 3
        const val RETRY_MS = 20_000L
        const val SSID_WAIT_MS = 180_000L
        const val STALE_MS = 30_000L
        // The longest single outage the ride waits through before it ends as LINK_LOST.
        const val OUTAGE_MS = 5L * 60_000L
    }
}
