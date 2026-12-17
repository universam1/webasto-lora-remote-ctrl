package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import webasto.protocol.HistorySample
import webasto.protocol.Trip

@OptIn(ExperimentalCoroutinesApi::class)
class HistorySyncTest {
    private val base = 1_700_000_000_000L
    private val addr = "AA:BB:CC:DD:EE:FF"

    // Counts the history requests and can make the download fail.
    private class Spy(private val d: DeviceSession, private val failHistory: Boolean = false) : DeviceSession by d {
        val ages = mutableListOf<Int>()
        override fun history(maxAgeMin: Int): Flow<HistoryEvent> {
            ages.add(maxAgeMin)
            return if (failHistory) flowOf(HistoryEvent.Progress(1, 2), HistoryEvent.Failed(DownloadFailure.DATA, "packet missing")) else d.history(maxAgeMin)
        }
    }

    private class Rig(val sync: HistorySync, val store: MemoryHistoryStore, val merged: MutableList<Pair<String, List<Trip>>>)

    private fun TestScope.rig(
        store: MemoryHistoryStore = MemoryHistoryStore(),
        flushMs: Long = 30_000,
        pauseGraceMs: Long = 0,
        hold: Flow<Boolean> = flowOf(false),
        session: () -> DeviceSession,
    ): Rig {
        val merged = mutableListOf<Pair<String, List<Trip>>>()
        val s = session()
        val sync = HistorySync(
            backgroundScope, { flowOf(s) }, store, TripSink { r, t, _ -> merged.add(r to t) },
            { base + currentTime }, StandardTestDispatcher(testScheduler), flushMs, pauseGraceMs = pauseGraceMs, hold = hold,
        )
        return Rig(sync, store, merged)
    }

    private fun TestScope.fake(s: DemoScenario = DemoScenario.DEFAULT) = FakeSession(backgroundScope, s, { base + currentTime })

    @Test
    fun aReceiverConnectionRecordsDownloadsFillsAndStoresTheHistoryAndTheTrips() = runTest {
        val f = fake()
        val r = rig { f }
        r.sync.watch(addr.lowercase(), demo = false)
        f.start()
        advanceTimeBy(8000); runCurrent()
        assertEquals(addr, r.sync.key.value)
        val d = assertIs<DownloadState.Done>(r.sync.download.value)
        assertTrue(d.added > 100 && d.added <= d.received, "added ${d.added} of ${d.received}")
        val all = r.sync.allSamples()
        assertTrue(all.any { it.remote } && all.any { !it.remote }, "receiver samples and the live ones")
        assertTrue(all.zipWithNext().all { (a, b) -> a.tMs < b.tMs })
        assertTrue(r.sync.stats().remote > 0 && r.sync.stats().size == all.size)
        assertEquals(TripsKind.OK, r.sync.trips.value.kind)
        assertEquals(listOf(addr), r.merged.map { it.first })
        assertEquals(5, r.merged.single().second.size)
        assertNull(r.sync.trips.value.trips, "the list of a real unit lives in the logbook")
        assertTrue(r.store.rows.getValue(addr).size >= all.size - 5, "the download is stored")
        assertTrue(r.sync.connected.value)
        assertTrue(r.sync.receiver.value)
        assertTrue(r.sync.persistent)
    }

    @Test
    fun noDownloadStartsWhileTheLinkIsHeldForAnotherJobAndItRunsAfterwards() = runTest {
        val f = fake()
        val spy = Spy(f)
        val hold = kotlinx.coroutines.flow.MutableStateFlow(true)
        val r = rig(hold = hold) { spy }
        r.sync.watch(addr, demo = false)
        f.start()
        advanceTimeBy(8000); runCurrent()
        assertTrue(spy.ages.isEmpty(), "no history request while held")
        assertEquals(DownloadState.Idle, r.sync.download.value)
        assertTrue(r.sync.allSamples().isNotEmpty(), "live samples are still recorded")

        hold.value = false
        advanceTimeBy(8000); runCurrent()
        assertEquals(1, spy.ages.size)
        assertIs<DownloadState.Done>(r.sync.download.value)
        assertEquals(TripsKind.OK, r.sync.trips.value.kind)
    }

    @Test
    fun liveSamplesAreAppendedToTheStoreEveryFlushInterval() = runTest {
        val f = fake()
        val r = rig { f }
        r.sync.watch(addr, demo = false)
        f.start()
        advanceTimeBy(8000); runCurrent()
        val stored = r.store.rows.getValue(addr).size
        advanceTimeBy(65_000); runCurrent()
        val rows = r.store.rows.getValue(addr)
        assertTrue(rows.size > stored + 8, "stored $stored, now ${rows.size}")
        assertTrue(rows.count { !it.remote } >= 8, "own rows ${rows.count { !it.remote }}")
        assertEquals(rows.size, rows.map { it.tMs }.toSet().size, "no time twice")
    }

    @Test
    fun theCacheIsLoadedFirstAndTheRequestAsksOnlyForWhatIsMissing() = runTest {
        val store = MemoryHistoryStore()
        store.rows[addr] = (1..3).map { HistorySample(base - 10 * 60000L - it * 5000L, interior = 19.0) }.reversed().toMutableList()
        val spy = Spy(fake())
        val r = rig(store) { spy }
        r.sync.watch(addr, demo = false)
        runCurrent()
        assertEquals(3, r.sync.stats().size, "the cached history is there before any connection")
        spy.start()
        advanceTimeBy(8000); runCurrent()
        assertEquals(1, spy.ages.size)
        assertTrue(spy.ages[0] in 12..14, "age ${spy.ages[0]}")
        assertTrue(r.sync.stats().size > 3)
    }

    @Test
    fun theDownloadRunsOncePerConnectionAndAgainAfterAReconnect() = runTest {
        val spy = Spy(fake())
        val r = rig { spy }
        r.sync.watch(addr, demo = false)
        spy.start()
        advanceTimeBy(8000); runCurrent()
        assertEquals(listOf(0), spy.ages)
        advanceTimeBy(30_000)
        assertEquals(1, spy.ages.size, "statuses of the same connection do not ask again")
        spy.stop()
        advanceTimeBy(100); runCurrent()
        assertFalse(r.sync.connected.value)
        spy.start()
        advanceTimeBy(8000); runCurrent()
        assertEquals(2, spy.ages.size)
        assertTrue(spy.ages[1] in 2..4, "age ${spy.ages[1]}")
        assertIs<DownloadState.Done>(r.sync.download.value)
    }

    @Test
    fun aFailedDownloadKeepsTheLiveDataShowsTheErrorAndStillReadsTheTrips() = runTest {
        val spy = Spy(fake(), failHistory = true)
        val r = rig { spy }
        r.sync.watch(addr, demo = false)
        spy.start()
        advanceTimeBy(8000); runCurrent()
        val d = assertIs<DownloadState.Failed>(r.sync.download.value)
        assertEquals(DownloadFailure.DATA, d.failure)
        assertEquals("packet missing", d.message)
        assertTrue(r.sync.allSamples().isNotEmpty() && r.sync.allSamples().none { it.remote })
        assertEquals(TripsKind.OK, r.sync.trips.value.kind)
    }

    @Test
    fun aSenderRecordsLiveSamplesButAsksForNoHistoryAndNoTrips() = runTest {
        val f = fake(DemoScenario.SENDER)
        val r = rig { f }
        r.sync.watch(addr, demo = false)
        f.start()
        advanceTimeBy(8000); runCurrent()
        assertIs<DownloadState.Idle>(r.sync.download.value)
        assertEquals(TripsKind.IDLE, r.sync.trips.value.kind)
        val all = r.sync.allSamples()
        assertTrue(all.isNotEmpty() && all.none { it.remote })
        assertTrue(r.merged.isEmpty())
        assertTrue(r.sync.connected.value)
        assertFalse(r.sync.receiver.value, "the trip card stays hidden on a sender")
    }

    @Test
    fun theDemoUnitStaysInMemoryAndKeepsItsTripsInTheState() = runTest {
        val f = fake()
        val r = rig { f }
        r.sync.watch(null, demo = true)
        f.start()
        advanceTimeBy(8000); runCurrent()
        assertEquals(HistorySync.DEMO_KEY, r.sync.key.value)
        assertFalse(r.sync.persistent)
        assertIs<DownloadState.Done>(r.sync.download.value)
        assertTrue(r.sync.allSamples().isNotEmpty())
        assertEquals(listOf(5L, 4L, 3L, 2L, 1L), r.sync.trips.value.trips!!.map { it.id }, "newest first")
        advanceTimeBy(65_000); runCurrent()
        assertTrue(r.store.rows.isEmpty(), "nothing of the demo goes to the database")
        assertTrue(r.merged.isEmpty())
    }

    @Test
    fun clearEmptiesTheHistoryAndTheStore() = runTest {
        val f = fake()
        val r = rig { f }
        r.sync.watch(addr, demo = false)
        f.start()
        advanceTimeBy(8000); runCurrent()
        assertTrue(r.sync.stats().size > 0)
        val v = r.sync.version.value
        r.sync.clear()
        runCurrent()
        assertEquals(0, r.sync.stats().size)
        assertNull(r.sync.stats().firstMs)
        assertTrue(r.store.rows[addr].isNullOrEmpty())
        assertTrue(r.sync.version.value > v)
    }

    @Test
    fun watchingAnotherUnitSwitchesTheHistory() = runTest {
        val f = fake()
        val r = rig { f }
        r.sync.watch(addr, demo = false)
        f.start()
        advanceTimeBy(8000); runCurrent()
        f.stop()
        runCurrent()
        r.sync.watch("11:22:33:44:55:66", demo = false)
        runCurrent()
        assertEquals("11:22:33:44:55:66", r.sync.key.value)
        assertEquals(0, r.sync.stats().size)
        assertIs<DownloadState.Idle>(r.sync.download.value)
        r.sync.watch(null, demo = false)
        assertNull(r.sync.key.value)
    }

    @Test
    fun pauseLetsTheVisitHaveTheLinkAndStoresWhatIsPending() = runTest {
        val spy = Spy(fake())
        val r = rig { spy }
        r.sync.watch(addr, demo = false)
        spy.start()
        advanceTimeBy(8000); runCurrent()
        assertEquals(1, spy.ages.size)
        val stored = r.store.rows.getValue(addr).size
        val inMemory = r.sync.stats().size
        r.sync.pause()
        runCurrent()
        assertFalse(r.sync.connected.value)
        assertTrue(r.store.rows.getValue(addr).size > stored, "the samples since the last flush are stored")
        spy.stop()
        advanceTimeBy(100); runCurrent()
        spy.start()
        advanceTimeBy(8000); runCurrent()
        assertEquals(1, spy.ages.size, "a paused sync asks for nothing, though the link is Ready")
        assertEquals(inMemory, r.sync.stats().size, "and records nothing")
        r.sync.watch(addr, demo = false)
        advanceTimeBy(8000); runCurrent()
        assertEquals(2, spy.ages.size, "watch starts it again")
        assertTrue(r.sync.stats().size > inMemory, "the history stayed in memory")
    }

    // The cached rows of a unit; its tMs are before everything the fake produces.
    private fun cached() = (1..3).map { HistorySample(base - 10 * 60000L - it * 5000L, interior = 19.0) }.reversed().toMutableList()

    private class HookStore(val inner: MemoryHistoryStore = MemoryHistoryStore()) : HistoryStore {
        var onLoad: (() -> Unit)? = null
        var failLoad = false
        var replaces = 0
        override fun load(receiver: String): List<HistorySample> {
            onLoad?.also { onLoad = null }?.invoke()
            if (failLoad) throw IllegalStateException("db closed")
            return inner.load(receiver)
        }
        override fun append(receiver: String, samples: List<HistorySample>, minTMs: Long) = inner.append(receiver, samples, minTMs)
        override fun replace(receiver: String, samples: List<HistorySample>) { replaces++; inner.replace(receiver, samples) }
        override fun clear(receiver: String) = inner.clear(receiver)
    }

    @Test
    fun aLoadCancelledByPauseLeavesTheKeyUnloadedAndTheCacheIntact() = runTest {
        val store = HookStore().also { it.inner.rows[addr] = cached() }
        val f = fake()
        lateinit var sync: HistorySync
        sync = HistorySync(backgroundScope, { flowOf(f) }, store, TripSink { _, _, _ -> }, { base + currentTime }, StandardTestDispatcher(testScheduler), 30_000, pauseGraceMs = 0)
        // the screen goes away while the rows are being read
        store.onLoad = { sync.pause() }
        sync.watch(addr, demo = false)
        runCurrent()
        assertEquals(0, sync.stats().size, "the cancelled load did not mark anything as loaded")

        sync.watch(addr, demo = false)
        f.start()
        advanceTimeBy(8000); runCurrent()
        assertIs<DownloadState.Done>(sync.download.value)
        advanceTimeBy(65_000); runCurrent()
        val rows = store.inner.rows.getValue(addr)
        assertTrue(cached().all { c -> rows.any { it.tMs == c.tMs } }, "the cached rows survive the first persist")
        assertTrue(sync.stats().size >= 3 + 8)
    }

    @Test
    fun aFailedLoadNeverReplacesTheStore() = runTest {
        val store = HookStore().also { it.inner.rows[addr] = cached(); it.failLoad = true }
        val f = fake()
        val sync = HistorySync(backgroundScope, { flowOf(f) }, store, TripSink { _, _, _ -> }, { base + currentTime }, StandardTestDispatcher(testScheduler), 30_000, pauseGraceMs = 0)
        sync.watch(addr, demo = false)
        f.start()
        advanceTimeBy(8000); runCurrent()
        advanceTimeBy(65_000); runCurrent()
        assertIs<DownloadState.Done>(sync.download.value, "the download still works in memory")
        assertEquals(0, store.replaces)
        assertTrue(cached().all { c -> store.inner.rows.getValue(addr).any { it.tMs == c.tMs } })
    }

    @Test
    fun malformedDownloadDataIsAFailureNotACrash() = runTest {
        val f = fake()
        val bad = object : DeviceSession by f {
            override fun history(maxAgeMin: Int): Flow<HistoryEvent> {
                val h = webasto.protocol.HistoryHeader(3, 1, 1, 1, 0, 0, 10_000, 120_000)
                val recs = object : AbstractList<webasto.protocol.HistoryRecord>() {
                    override val size = 1
                    override fun get(index: Int): webasto.protocol.HistoryRecord = throw IllegalStateException("bad record")
                }
                return flowOf(HistoryEvent.Done(webasto.protocol.HistoryDownload(h, base + currentTime, recs)))
            }
        }
        val r = rig { bad }
        r.sync.watch(addr, demo = false)
        f.start()
        advanceTimeBy(8000); runCurrent()
        val d = assertIs<DownloadState.Failed>(r.sync.download.value)
        assertEquals(DownloadFailure.DATA, d.failure)
        assertEquals(TripsKind.OK, r.sync.trips.value.kind, "the trips are still read")
        assertTrue(r.sync.connected.value)
    }

    @Test
    fun aQuickWatchAfterPauseKeepsTheRunningDownloadAndTheLink() = runTest {
        val spy = Spy(fake())
        val r = rig(pauseGraceMs = 2000) { spy }
        r.sync.watch(addr, demo = false)
        spy.start()
        advanceTimeBy(8000); runCurrent()
        assertEquals(1, spy.ages.size)
        val done = r.sync.download.value

        // a rotation: stop, start again within the grace time
        r.sync.pause()
        advanceTimeBy(500); runCurrent()
        assertTrue(r.sync.connected.value, "still running during the grace time")
        r.sync.watch(addr, demo = false)
        advanceTimeBy(30_000); runCurrent()
        assertEquals(1, spy.ages.size, "no new download")
        assertTrue(r.sync.connected.value)
        assertTrue(done === r.sync.download.value)

        // a pause that is not cancelled takes effect after the grace time
        r.sync.pause()
        advanceTimeBy(1900); runCurrent()
        assertTrue(r.sync.connected.value)
        advanceTimeBy(200); runCurrent()
        assertFalse(r.sync.connected.value)
    }
}
