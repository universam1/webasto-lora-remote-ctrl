package dev.webasto.app

import webasto.logbook.HomeFlags
import webasto.logbook.RideAction
import webasto.logbook.RideEnd
import webasto.logbook.RidePolicy
import webasto.protocol.Status
import webasto.protocol.Trip

class LinkException(message: String, val reason: FailReason = FailReason.OTHER) : Exception(message)

// The whole visit shares one budget; every wait asks for what is left.
class Deadline(private val totalMs: Long, private val now: () -> Long) {
    private var end = now() + totalMs

    // A new budget, for the step after a long ride-along.
    fun restart() { end = now() + totalMs }

    fun remainingMs(): Long {
        val left = end - now()
        if (left <= 0) throw LinkException(Texts.TIMEOUT)
        return left
    }
}

// The screen is using the link for its own download; the visit leaves TimeSet and TripsGet to it (HistorySync does both).
class ScreenCoversException : Exception(Texts.SCREEN_COVERS)

// One authenticated connection to the receiver. All methods block and throw LinkException; close() ends the link.
interface ReceiverLink : AutoCloseable {
    // Connect, handshake, first Status.
    fun open(): Status

    // TimeSet; returns the result code of the receiver (1 Ok, 3 NotAdopted, 4 Unsupported ...).
    fun setTime(epochS: Long): Int

    // TripsGet; the complete list, oldest first.
    fun getTrips(): List<Trip>

    // Ride-along: the state of the link and the newest Status, without blocking. A link that does not know it stays up.
    fun sample(): LinkSample = LinkSample(true, null, 0)

    // Starts the budget of the visit again before a step that follows a long ride-along.
    fun rearm() {}

    // Ride-along: the link reconnects by itself after a drop while on. Always turned off again at the end of the ride.
    fun keepReconnecting(on: Boolean) {}
}

// up: the connection is Ready. status: the newest Status (null when there is none; after a drop the last one), ageMs: how
// old it is. gaveUp: the session has ended for good and does not reconnect (fatal failure, stop()).
class LinkSample(val up: Boolean, val status: Status?, val ageMs: Long, val gaveUp: Boolean = false)

class Visit(
    val receiver: String,
    val timeMs: Long,
    val odometerKm: Long?,
    val ignitionOn: Boolean?,
    val ok: Boolean,
    val message: String,
)

interface VisitStore {
    // Merges into the stored trips of the receiver and sets the home flags (ignitionOn is the one of the first Status);
    // returns how many are stored afterwards.
    fun mergeTrips(receiver: String, incoming: List<Trip>, ignitionOn: Boolean?): Int

    // The same for the ride-along evaluation; retryHome: the phone showed no usable WLAN name yet (none or unknown).
    fun mergeForRide(receiver: String, incoming: List<Trip>, ignitionOn: Boolean?): Merged =
        Merged(mergeTrips(receiver, incoming, ignitionOn), false)

    fun addVisit(visit: Visit)
}

class Merged(val total: Int, val retryHome: Boolean)

// The visit in a fixed order: first Status, TimeSet, TripsGet, merge, uplink, visit row. A failure ends the visit; nothing is retried.
class VisitRunner(
    private val store: VisitStore,
    private val clockMs: () -> Long,
    private val progress: (String) -> Unit = {},
    private val log: (String) -> Unit = {},
    // Runs after the link is closed, with the first Status when there was one; returns text for the visit message.
    private val uplink: (String, Status?) -> String = { _, _ -> "" },
    // Ride-along: true while the feature is on (read again at every step). Off by default.
    private val rideOn: () -> Boolean = { false },
    private val monoMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    private class Ride(val reason: RideEnd, val minutes: Long, val status: Status?)

    fun run(link: ReceiverLink, receiver: String): Visit {
        val startMs = clockMs()
        var odometer: Long? = null
        var ignition: Boolean? = null
        var status: Status? = null
        var visit = try {
            link.use {
                progress(Texts.CONNECTING)
                val st = it.open()
                status = st
                odometer = st.odometerKm
                ignition = st.ignitionOn
                log("STATUS odo=${st.odometerKm ?: "?"} ignition=${st.ignitionOn}")

                try {
                    progress(Texts.SETTING_TIME)
                    log("TIMESET result=${it.setTime(clockMs() / 1000)}")

                    progress(Texts.READING_TRIPS)
                    val trips = it.getTrips()

                    progress(Texts.STORING_TRIPS)
                    val total = store.mergeTrips(receiver, trips, ignition)
                    var message = Texts.visitOk(trips.size, total)
                    // The ride-along also takes a visit that starts right after the ignition went off (the beacon at
                    // ignition off), when a trip ended inside the home window: same final step, the download just done.
                    val arrival = ignition == false && HomeFlags.arrivedRecently(trips, clockMs())
                    if ((ignition == true || arrival) && rideOn()) {
                        val first = runCatching { uplink(receiver, status) }.onFailure { e -> log("FAIL uplink ${e.message}") }.getOrDefault("")
                        if (first.isNotEmpty()) log("UPLINK $first")
                        val ride = ride(it, receiver, st, if (arrival) trips else null)
                        ride.status?.let { latest ->
                            status = latest
                            odometer = latest.odometerKm ?: odometer
                            ignition = latest.ignitionOn
                        }
                        message += "; " + Texts.rideEnded(ride.reason, ride.minutes)
                    }
                    Visit(receiver, startMs, odometer, ignition, true, message)
                } catch (e: ScreenCoversException) {
                    log("SCREEN_COVERS")
                    Visit(receiver, startMs, odometer, ignition, true, Texts.SCREEN_COVERS)
                }
            }
        } catch (e: Exception) {
            log("FAIL ${e.javaClass.simpleName}: ${e.message}")
            Visit(receiver, startMs, odometer, ignition, false, e.message ?: e.javaClass.simpleName)
        }
        val sent = runCatching { uplink(receiver, status) }.onFailure { log("FAIL uplink ${it.message}") }.getOrDefault("")
        if (sent.isNotEmpty()) visit = Visit(receiver, startMs, odometer, ignition, visit.ok, visit.message + "; " + sent)
        runCatching { store.addVisit(visit) }.onFailure { log("FAIL store ${it.message}") }
        return visit
    }

    private fun newestOpen(trips: List<Trip>) = trips.maxByOrNull { it.id }?.open == true

    // The link stays open while the Status shows the ignition on, and reconnects after a drop; RidePolicy decides every
    // step. arrivalTrips: the visit began with the ignition off and has just downloaded these trips, so the final download
    // is only repeated when the newest of them was still open.
    private fun ride(link: ReceiverLink, receiver: String, first: Status, arrivalTrips: List<Trip>?): Ride {
        val startOff = arrivalTrips != null
        val t0 = monoMs()
        val policy = RidePolicy(t0, startOff = startOff)
        var latest = first
        var trips: List<Trip> = arrivalTrips ?: emptyList()
        if (arrivalTrips != null) policy.downloaded(t0, newestOpen(arrivalTrips))
        var shown: String? = null
        log(if (startOff) "RIDE start after ignition off" else "RIDE start")
        fun show(text: String) { if (text != shown) { shown = text; progress(text) } }
        link.keepReconnecting(true)
        try {
            while (true) {
                val sample = link.sample()
                sample.status?.let { latest = it }
                when (val action = policy.next(monoMs(), sample.up, latest.ignitionOn, sample.ageMs, rideOn(), sample.gaveUp)) {
                    RideAction.Hold -> {
                        show(if (policy.phase == RidePolicy.Phase.HOLD) Texts.RIDING else Texts.ARRIVING)
                        sleep(RIDE_POLL_MS)
                    }
                    RideAction.Download -> {
                        show(Texts.READING_TRIPS)
                        log("RIDE ignition off, download")
                        try {
                            link.rearm()
                            trips = link.getTrips()
                            policy.downloaded(monoMs(), newestOpen(trips))
                        } catch (e: ScreenCoversException) {
                            policy.abort(RideEnd.SCREEN_COVERS)
                        } catch (e: Exception) {
                            log("FAIL ride download ${e.message}")
                            policy.abort(RideEnd.DOWNLOAD_FAILED)
                        }
                    }
                    RideAction.Evaluate -> {
                        show(Texts.ARRIVING)
                        try {
                            val m = store.mergeForRide(receiver, trips, latest.ignitionOn)
                            policy.evaluated(monoMs(), m.retryHome)
                        } catch (e: Exception) {
                            log("FAIL ride evaluate ${e.message}")
                            policy.abort(RideEnd.ERROR)
                        }
                    }
                    is RideAction.End -> {
                        val minutes = (monoMs() - t0) / 60_000
                        log("RIDE end ${action.reason} after $minutes min")
                        return Ride(action.reason, minutes, latest)
                    }
                }
            }
        } finally {
            link.keepReconnecting(false)
        }
    }

    private companion object {
        const val RIDE_POLL_MS = 1_000L
    }
}
