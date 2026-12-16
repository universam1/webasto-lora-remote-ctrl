package dev.webasto.app

import webasto.protocol.Status
import webasto.protocol.Trip

class LinkException(message: String, val reason: FailReason = FailReason.OTHER) : Exception(message)

// The whole visit shares one budget; every wait asks for what is left.
class Deadline(totalMs: Long, private val now: () -> Long) {
    private val end = now() + totalMs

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
}

class Visit(
    val receiver: String,
    val timeMs: Long,
    val odometerKm: Long?,
    val ignitionOn: Boolean?,
    val ok: Boolean,
    val message: String,
)

interface VisitStore {
    // Merges into the stored trips of the receiver; returns how many are stored afterwards.
    fun mergeTrips(receiver: String, incoming: List<Trip>): Int
    fun addVisit(visit: Visit)
}

// The visit in a fixed order: first Status, TimeSet, TripsGet, merge, uplink, visit row. A failure ends the visit; nothing is retried.
class VisitRunner(
    private val store: VisitStore,
    private val clockMs: () -> Long,
    private val progress: (String) -> Unit = {},
    private val log: (String) -> Unit = {},
    // Runs after the link is closed, with the first Status when there was one; returns text for the visit message.
    private val uplink: (String, Status?) -> String = { _, _ -> "" },
) {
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
                    val total = store.mergeTrips(receiver, trips)
                    Visit(receiver, startMs, odometer, ignition, true, Texts.visitOk(trips.size, total))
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
}
