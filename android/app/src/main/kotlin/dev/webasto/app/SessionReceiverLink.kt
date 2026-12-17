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
    // The wall clock, for the stamps of the Status (epoch ms).
    private val clockMs: () -> Long = System::currentTimeMillis,
    // How long a command of the screen (a download, mostly) may keep the visit waiting before the visit leaves the
    // history and the trips to the screen.
    private val coverWaitMs: Long = COVER_WAIT_MS,
    // Monotonic, for the age of the Status and the cover wait: the phone's clock may step during a ride (SystemClock.elapsedRealtime).
    private val monoMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : ReceiverLink {
    private var session: DeviceSession? = null
    private var held = false

    // The Status sample sample() saw last and when (monoMs); only the visit thread calls sample().
    private var seen: StatusSample? = null
    private var seenAtMs = 0L

    private fun <T> bounded(block: suspend () -> T): T = try {
        runBlocking { withTimeout(deadline.remainingMs()) { block() } }
    } catch (e: TimeoutCancellationException) {
        throw LinkException(Texts.TIMEOUT, FailReason.TIMEOUT)
    }

    override fun open(): Status {
        val s = try {
            owner.acquireVisit(address)
        } catch (e: LinkException) {
            throw e
        } catch (e: Exception) {
            throw LinkException(e.message ?: Texts.CONNECT_FAILED)
        } ?: throw LinkException(Texts.KEY_MISSING, FailReason.WRONG_PASSPHRASE)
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

    // The age counts from the poll that first saw the sample (every heartbeat is a new object), so it does not depend on
    // the wall clock stamp of the Status.
    override fun sample(): LinkSample {
        val s = session ?: return LinkSample(false, null, Long.MAX_VALUE)
        val st = s.status.value
        val now = monoMs()
        if (st !== seen) { seen = st; seenAtMs = now }
        val state = s.state.value
        val gaveUp = state is ConnState.Failed || (state is ConnState.Disconnected && state.retryInS == null)
        return LinkSample(state is ConnState.Ready, st?.status, if (st == null) Long.MAX_VALUE else now - seenAtMs, gaveUp)
    }

    override fun rearm() = deadline.restart()

    override fun keepReconnecting(on: Boolean) { session?.keepReconnecting(on) }

    private fun live(): DeviceSession = session ?: throw LinkException(Texts.NOT_CONNECTED)

    // Calls until the session is no longer busy with something of the screen; after coverWaitMs of Busy the screen covers
    // the visit's step (ScreenCoversException), so that a long download never costs the visit its deadline.
    private fun <T> unlessCovered(isBusy: (T) -> Boolean, call: suspend () -> T): T = bounded {
        val until = monoMs() + coverWaitMs
        var r = call()
        while (isBusy(r)) {
            if (monoMs() >= until) throw ScreenCoversException()
            delay(BUSY_POLL_MS)
            r = call()
        }
        r
    }

    override fun setTime(epochS: Long): Int {
        val s = live()
        val o = unlessCovered({ it.failure == CommandFailure.BUSY }) { s.setTime(epochS) }
        return o.result?.result ?: throw LinkException(failText(o))
    }

    override fun getTrips(): List<Trip> {
        val s = live()
        val result = unlessCovered<TripsResult>({ it is TripsResult.Failed && it.failure == DownloadFailure.BUSY }) { s.trips(retryBusy = false) }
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
        const val BUSY_POLL_MS = 250L
        const val COVER_WAIT_MS = 3_000L
        const val CLOSE_WAIT_MS = 2_500L
    }
}
