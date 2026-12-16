package dev.webasto.app

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import webasto.protocol.Role
import webasto.protocol.Status
import webasto.protocol.Trip

// The visit on the shared session: blocks the visit thread, every wait is bounded by the visit's Deadline.
// close() gives the visit's hold back; the link itself closes only when no screen holds it either.
class SessionReceiverLink(
    private val owner: LinkOwner,
    private val address: String,
    private val deadline: Deadline,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : ReceiverLink {
    private var session: DeviceSession? = null
    private var held = false

    private fun <T> bounded(block: suspend () -> T): T = try {
        runBlocking { withTimeout(deadline.remainingMs()) { block() } }
    } catch (e: TimeoutCancellationException) {
        throw LinkException(Texts.TIMEOUT, FailReason.TIMEOUT)
    }

    override fun open(): Status {
        val s = owner.acquireVisit(address) ?: throw LinkException(Texts.KEY_MISSING, FailReason.WRONG_PASSPHRASE)
        session = s
        held = true
        val since = clockMs() - FRESH_MS
        return bounded {
            val info = try {
                s.awaitReady()
            } catch (e: SessionFailed) {
                throw LinkException(e.message ?: Texts.CONNECT_FAILED, e.reason)
            }
            if (info.role != Role.RECEIVER) throw LinkException(Texts.NOT_A_RECEIVER)
            // A Status that is still fresh from the screen's connection counts; else the next heartbeat (every 5 s).
            s.status.first { it != null && it.receivedAtMs >= since }!!.status
        }
    }

    private fun live(): DeviceSession = session ?: throw LinkException(Texts.NOT_CONNECTED)

    // A command of the screen that is still running blocks ours; wait for it inside the deadline.
    override fun setTime(epochS: Long): Int {
        val s = live()
        val o = bounded {
            var r = s.setTime(epochS)
            while (r.failure == CommandFailure.BUSY) {
                delay(BUSY_POLL_MS)
                r = s.setTime(epochS)
            }
            r
        }
        return o.result?.result ?: throw LinkException(failText(o))
    }

    override fun getTrips(): List<Trip> {
        val s = live()
        // A download of the screen blocks ours as well; wait for it inside the deadline.
        val result = bounded {
            var r = s.trips(retryBusy = false)
            while (r is TripsResult.Failed && r.failure == DownloadFailure.BUSY) {
                delay(BUSY_POLL_MS)
                r = s.trips(retryBusy = false)
            }
            r
        }
        return when (val r = result) {
            is TripsResult.Ok -> r.trips
            is TripsResult.Failed -> throw LinkException(
                when (r.failure) {
                    DownloadFailure.UNSUPPORTED -> Texts.FIRMWARE_TOO_OLD
                    DownloadFailure.BUSY -> Texts.COMMAND_RUNNING
                    DownloadFailure.DATA -> Texts.tripError(r.message ?: "")
                    DownloadFailure.TIMEOUT -> Texts.TRIPS_TIMEOUT
                    DownloadFailure.DISCONNECTED, DownloadFailure.NOT_CONNECTED -> Texts.DISCONNECTED
                    DownloadFailure.DEVICE -> Texts.tripsFailed("Ergebnis ${r.code}")
                }
            )
        }
    }

    private fun failText(o: CommandOutcome) = when (o.failure) {
        CommandFailure.TIMEOUT -> Texts.TIMEOUT
        CommandFailure.NOT_CONNECTED -> Texts.NOT_CONNECTED
        CommandFailure.SEND_FAILED -> o.detail ?: Texts.CONNECT_FAILED
        else -> Texts.DISCONNECTED
    }

    override fun close() {
        if (!held) return
        held = false
        val job = owner.releaseVisit(address)
        // The Bluetooth stack frees the link a moment after disconnect; the service waits for it before it stops.
        runBlocking { withTimeoutOrNull(CLOSE_WAIT_MS) { job.join() } }
    }

    private companion object {
        const val FRESH_MS = 10_000L
        const val BUSY_POLL_MS = 500L
        const val CLOSE_WAIT_MS = 2_500L
    }
}
