package dev.webasto.app

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import webasto.logbook.RidePolicy
import webasto.protocol.Proto
import webasto.protocol.Role
import webasto.protocol.Trip

// The visit on real threads: VisitRunner blocks, the session runs on its own serial dispatcher.
@OptIn(ExperimentalCoroutinesApi::class)
class SessionReceiverLinkTest {
    private val k = ByteArray(32) { (it + 1).toByte() }
    private val address = "AA:BB:CC:DD:EE:01"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val rx = FakeReceiver(k)
    private val owner = LinkOwner(scope, real = { GattSession(it, rx, k, scope) }, graceMs = 0)

    private class Store : VisitStore {
        val visits = mutableListOf<Visit>()
        var merged: List<Trip> = emptyList()
        override fun mergeTrips(receiver: String, incoming: List<Trip>, ignitionOn: Boolean?): Int { merged = incoming; return incoming.size }
        override fun addVisit(visit: Visit) { visits.add(visit) }
    }

    @AfterTest
    fun tearDown() { scope.cancel() }

    // connect() loads the session in the background; it appears in session().
    private fun screenOf(o: LinkOwner): DeviceSession {
        o.connect(address)
        return runBlocking { o.session(address).filterNotNull().first() }
    }

    private fun link(budgetMs: Long = 10_000) = SessionReceiverLink(owner, address, Deadline(budgetMs, System::currentTimeMillis))

    @Test
    fun aVisitReadsTheUnitMergesTheTripsAndClosesTheLink() {
        val store = Store()
        val order = mutableListOf<String>()
        val v = VisitRunner(store, System::currentTimeMillis, progress = { order.add(it) }).run(link(), address)

        assertTrue(v.ok, v.message)
        assertEquals(123_456L, v.odometerKm)
        assertEquals(3, store.merged.size)
        assertEquals(Texts.visitOk(3, 3), v.message)
        assertEquals(listOf(Proto.OP_TIME_SET, Proto.OP_TRIPS_GET), rx.ops())
        assertEquals(listOf(Texts.CONNECTING, Texts.SETTING_TIME, Texts.READING_TRIPS, Texts.STORING_TRIPS), order)
        assertEquals(1, rx.disconnects)
        assertEquals(0, owner.holds(address))
    }

    @Test
    fun theVisitSharesTheConnectionOfTheScreenAndLeavesItOpen() {
        val screen = screenOf(owner)
        runBlocking { screen.awaitReady() }
        val v = VisitRunner(Store(), System::currentTimeMillis).run(link(), address)

        assertTrue(v.ok, v.message)
        assertEquals(1, rx.connects)
        assertEquals(0, rx.disconnects)
        assertTrue(screen.state.value is ConnState.Ready)
        // the unit sent the screen's first Status; the visit took that one (or a newer heartbeat)
        assertEquals(1, owner.holds(address))
        owner.releaseAll()
        runBlocking { screen.state.first { it is ConnState.Disconnected } }
        assertEquals(1, rx.disconnects)
    }

    @Test
    fun aVisitDuringTheScreensHistoryDownloadWaitsForItAndSucceeds() {
        rx.handler = { op, id, _ ->
            if (op == Proto.OP_HISTORY_GET) {
                rx.result(id, 0)
                // the download ends about a second later, from another thread like a radio would
                Thread {
                    Thread.sleep(1000)
                    synchronized(rx) {
                        rx.historyFrames(id).forEach { rx.notifySealed(Proto.CHR_HISTORY, Proto.HISTORY_UUID, it) }
                        rx.result(id, 3, 1)
                    }
                }.start()
                true
            } else false
        }
        val screen = screenOf(owner)
        runBlocking { screen.awaitReady() }
        val download = scope.launch { screen.history(0).toList() }
        Thread.sleep(200)
        assertTrue(screen.busy.value)

        val v = VisitRunner(Store(), System::currentTimeMillis).run(link(), address)
        assertTrue(v.ok, v.message)
        assertEquals(1, rx.connects)
        runBlocking { download.join() }
        assertTrue(screen.state.value is ConnState.Ready)
    }

    @Test
    fun aVisitDuringALongDownloadLeavesTheHistoryToTheScreenAndStillSucceeds() {
        var finished = false
        rx.handler = { op, id, _ ->
            if (op == Proto.OP_HISTORY_GET) {
                rx.result(id, 0)
                Thread {
                    Thread.sleep(2500)
                    synchronized(rx) {
                        rx.historyFrames(id).forEach { rx.notifySealed(Proto.CHR_HISTORY, Proto.HISTORY_UUID, it) }
                        rx.result(id, 3, 1)
                        finished = true
                    }
                }.start()
                true
            } else false
        }
        val screen = screenOf(owner)
        runBlocking { screen.awaitReady() }
        val download = scope.launch { screen.history(0).toList() }
        Thread.sleep(200)
        assertTrue(screen.busy.value)

        val store = Store()
        val t0 = System.currentTimeMillis()
        // a short deadline would have failed the old visit that waited for the download
        val l = SessionReceiverLink(owner, address, Deadline(2_000, System::currentTimeMillis), coverWaitMs = 400)
        val v = VisitRunner(store, System::currentTimeMillis).run(l, address)
        assertTrue(v.ok, v.message)
        assertEquals(Texts.SCREEN_COVERS, v.message)
        assertEquals(123_456L, v.odometerKm)
        assertTrue(System.currentTimeMillis() - t0 < 2_000)
        assertTrue(store.merged.isEmpty())
        assertFalse(finished)
        assertEquals(listOf(Proto.OP_HISTORY_GET), rx.ops(), "no TimeSet and no TripsGet into the stream")
        runBlocking { download.join() }
        assertTrue(screen.state.value is ConnState.Ready)
    }

    @Test
    fun aVisitThatCannotOpenTheSessionReportsWhyInsteadOfCrashing() {
        val o = LinkOwner(scope, real = { throw LinkException(Texts.BLUETOOTH_UNAVAILABLE) }, graceMs = 0)
        val v = VisitRunner(Store(), System::currentTimeMillis).run(SessionReceiverLink(o, address, Deadline(10_000, System::currentTimeMillis)), address)
        assertFalse(v.ok)
        assertEquals(Texts.BLUETOOTH_UNAVAILABLE, v.message)
    }

    @Test
    fun aSenderIsNotAReceiver() {
        val sender = FakeReceiver(k, role = Role.SENDER)
        val o = LinkOwner(scope, real = { GattSession(it, sender, k, scope) }, graceMs = 0)
        val v = VisitRunner(Store(), System::currentTimeMillis).run(SessionReceiverLink(o, address, Deadline(10_000, System::currentTimeMillis)), address)
        assertFalse(v.ok)
        assertEquals(Texts.NOT_A_RECEIVER, v.message)
        assertEquals(1, sender.disconnects)
    }

    @Test
    fun aWrongPassphraseEndsTheVisitWithoutRetry() {
        val other = FakeReceiver(ByteArray(32) { 9 })
        val o = LinkOwner(scope, real = { GattSession(it, other, k, scope) }, graceMs = 0)
        val v = VisitRunner(Store(), System::currentTimeMillis).run(SessionReceiverLink(o, address, Deadline(10_000, System::currentTimeMillis)), address)
        assertFalse(v.ok)
        assertEquals(Texts.WRONG_PASSPHRASE, v.message)
        assertEquals(1, other.connects)
    }

    @Test
    fun aMissingKeyIsRecordedLikeBefore() {
        val o = LinkOwner(scope, real = { null }, graceMs = 0)
        val store = Store()
        val v = VisitRunner(store, System::currentTimeMillis).run(SessionReceiverLink(o, address, Deadline(10_000, System::currentTimeMillis)), address)
        assertFalse(v.ok)
        assertEquals(Texts.KEY_MISSING, v.message)
        assertEquals(1, store.visits.size)
    }

    @Test
    fun theDeadlineBoundsAUnitThatNeverAnswers() {
        val silent = FakeReceiver(k).also { it.silentAuth = true }
        val o = LinkOwner(scope, real = { GattSession(it, silent, k, scope) }, graceMs = 0)
        val t0 = System.currentTimeMillis()
        val v = VisitRunner(Store(), System::currentTimeMillis).run(SessionReceiverLink(o, address, Deadline(1_000, System::currentTimeMillis)), address)
        assertFalse(v.ok)
        assertEquals(Texts.TIMEOUT, v.message)
        assertTrue(System.currentTimeMillis() - t0 < 4_000)
    }

    @Test
    fun aTripsFailureKeepsTheWordingOfTheOldLink() {
        rx.handler = { op, id, _ ->
            if (op == Proto.OP_TRIPS_GET) { rx.result(id, 4, 4); true } else false
        }
        val v = VisitRunner(Store(), System::currentTimeMillis).run(link(), address)
        assertFalse(v.ok)
        assertEquals(Texts.FIRMWARE_TOO_OLD, v.message)
    }

    @Test
    fun theAgeOfTheStatusFollowsTheMonotonicClockAndNotTheWallClock() {
        val wall = AtomicLong(1_700_000_000_000L)
        var mono = 5_000L
        val o = LinkOwner(scope, real = { GattSession(it, rx, k, scope, clock = { wall.get() }) }, graceMs = 0)
        val l = SessionReceiverLink(o, address, Deadline(10_000, System::currentTimeMillis), clockMs = { wall.get() }, monoMs = { mono })
        l.open()
        assertEquals(0L, l.sample().ageMs)
        wall.addAndGet(3_600_000)
        assertEquals(0L, l.sample().ageMs, "a clock step forward")
        wall.addAndGet(-7_200_000)
        mono += 4_000
        assertEquals(4_000L, l.sample().ageMs, "a clock step back")
        mono += 30_000
        assertTrue(l.sample().ageMs > RidePolicy.STALE_MS)
        rx.status()
        var fresh = false
        repeat(100) { if (!fresh && l.sample().ageMs == 0L) fresh = true else if (!fresh) Thread.sleep(20) }
        assertTrue(fresh, "a new heartbeat starts the age again")
        assertFalse(l.sample().gaveUp)
        l.close()
    }

    @Test
    fun aRideThatLosesTheLinkWhileTheIgnitionIsOnReconnectsAndEndsAtTheArrival() {
        val ignition = AtomicBoolean(true)
        rx.statusBytes = { TestFrames.status(123_456, ignition = ignition.get()) }
        var mono = 0L
        var polls = 0
        var flipped = false
        val l = SessionReceiverLink(owner, address, Deadline(10_000, System::currentTimeMillis), monoMs = { mono })
        val runner = VisitRunner(Store(), System::currentTimeMillis, rideOn = { true }, monoMs = { mono }, sleep = { ms ->
            mono += ms
            Thread.sleep(20)
            polls++
            if (polls == 3) rx.dropLink()
            if (polls > 3 && !flipped && rx.connects >= 2 && owner.current(address)?.state?.value is ConnState.Ready) {
                flipped = true
                ignition.set(false)
                rx.status()
            }
        })
        val v = runner.run(l, address)

        assertTrue(v.ok, v.message)
        assertEquals(2, rx.connects)
        assertTrue(flipped)
        assertTrue(v.message.contains("Ankunft ausgewertet"), v.message)
        assertEquals(false, v.ignitionOn)
        assertEquals(0, owner.holds(address))
    }

    @Test
    fun aRideWhoseSessionGaveUpEndsAsLinkLost() {
        val unit = FakeReceiver(k)
        val o = LinkOwner(scope, real = { GattSession(it, unit, k, scope) }, graceMs = 0)
        unit.statusBytes = { TestFrames.status(123_456, ignition = true) }
        var mono = 0L
        var polls = 0
        val l = SessionReceiverLink(o, address, Deadline(10_000, System::currentTimeMillis), monoMs = { mono })
        val runner = VisitRunner(Store(), System::currentTimeMillis, rideOn = { true }, monoMs = { mono }, sleep = { ms ->
            mono += ms
            Thread.sleep(20)
            // the unit turns away every key from now on
            if (++polls == 2) { unit.rejectProof = true; unit.dropLink() }
        })
        val v = runner.run(l, address)
        assertTrue(v.ok, v.message)
        assertTrue(v.message.contains("Verbindung verloren"), v.message)
        assertTrue(unit.connects >= 2)
    }
}
