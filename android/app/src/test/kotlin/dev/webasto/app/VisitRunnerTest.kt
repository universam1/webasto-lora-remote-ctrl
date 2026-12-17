package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import webasto.protocol.Status
import webasto.protocol.Trip

private class FakeLink(
    private val events: MutableList<String>,
    private val failAt: String? = null,
    private val coverAt: String? = null,
    private val trips: List<Trip> = emptyList(),
) : ReceiverLink {
    var timeSetEpochS = -1L

    private fun step(name: String) {
        events.add(name)
        if (name == failAt) throw LinkException("Fehler bei $name")
        if (name == coverAt) throw ScreenCoversException()
    }

    override fun open(): Status { step("open"); return status(123_456, true) }
    override fun setTime(epochS: Long): Int { timeSetEpochS = epochS; step("setTime"); return 1 }
    override fun getTrips(): List<Trip> { step("getTrips"); return trips }
    override fun close() { events.add("close") }
}

private class FakeStore(private val events: MutableList<String>) : VisitStore {
    val visits = mutableListOf<Visit>()
    var merged: Pair<String, List<Trip>>? = null
    var ignition: Boolean? = null

    override fun mergeTrips(receiver: String, incoming: List<Trip>, ignitionOn: Boolean?): Int {
        events.add("merge")
        ignition = ignitionOn
        merged = receiver to incoming
        return incoming.size + 5
    }

    override fun addVisit(visit: Visit) { events.add("visit"); visits.add(visit) }
}

class VisitRunnerTest {
    private val events = mutableListOf<String>()
    private val store = FakeStore(events)

    @Test
    fun runsTimeSetThenTripsThenMergeThenRecordsTheVisit() {
        val trips = listOf(trip(1), trip(2))
        val link = FakeLink(events, trips = trips)
        val progress = mutableListOf<String>()
        val v = VisitRunner(store, { 1_700_000_123_456L }, progress::add).run(link, "AA:BB:CC:DD:EE:FF")

        assertEquals(listOf("open", "setTime", "getTrips", "merge", "close", "visit"), events)
        assertEquals(1_700_000_123L, link.timeSetEpochS)
        assertEquals("AA:BB:CC:DD:EE:FF", store.merged!!.first)
        assertEquals(2, store.merged!!.second.size)
        assertEquals(true, store.ignition, "the ignition of the first Status goes to the home flag decision")
        assertTrue(v.ok)
        assertEquals(123_456L, v.odometerKm)
        assertEquals(true, v.ignitionOn)
        assertEquals(Texts.visitOk(2, 7), v.message)
        assertEquals(listOf(Texts.CONNECTING, Texts.SETTING_TIME, Texts.READING_TRIPS, Texts.STORING_TRIPS), progress)
        assertEquals(1_700_000_123_456L, store.visits.single().timeMs)
    }

    @Test
    fun uplinkRunsAfterTheLinkClosedAndExtendsTheMessage() {
        val link = FakeLink(events, trips = listOf(trip(1)))
        val seen = mutableListOf<Pair<String, Int?>>()
        val v = VisitRunner(store, { 0L }, uplink = { r, st -> events.add("uplink"); seen.add(r to st?.odometerKm?.toInt()); "MQTT ok" })
            .run(link, "AA:BB:CC:DD:EE:FF")
        assertEquals(listOf("open", "setTime", "getTrips", "merge", "close", "uplink", "visit"), events)
        assertEquals(listOf<Pair<String, Int?>>("AA:BB:CC:DD:EE:FF" to 123_456), seen)
        assertEquals(Texts.visitOk(1, 6) + "; MQTT ok", v.message)
        assertTrue(v.ok)
        assertEquals(v.message, store.visits.single().message)
    }

    @Test
    fun uplinkStillRunsAfterAFailedLinkWithoutStatus() {
        val link = FakeLink(events, failAt = "open")
        var gotStatus = true
        val v = VisitRunner(store, { 0L }, uplink = { _, st -> gotStatus = st != null; "Nextcloud: 1 gesendet" }).run(link, "A")
        assertEquals(false, gotStatus)
        assertFalse(v.ok)
        assertTrue(v.message.endsWith("; Nextcloud: 1 gesendet"), v.message)
    }

    @Test
    fun aThrowingUplinkDoesNotLoseTheVisit() {
        val link = FakeLink(events)
        val v = VisitRunner(store, { 0L }, uplink = { _, _ -> throw IllegalStateException("boom") }).run(link, "A")
        assertTrue(v.ok)
        assertEquals(1, store.visits.size)
    }

    @Test
    fun aFailureEndsTheVisitWithoutRetryOrMerge() {
        val link = FakeLink(events, failAt = "getTrips")
        val v = VisitRunner(store, { 0L }).run(link, "AA:BB:CC:DD:EE:FF")

        assertEquals(listOf("open", "setTime", "getTrips", "close", "visit"), events)
        assertFalse(v.ok)
        assertEquals("Fehler bei getTrips", v.message)
        assertEquals(123_456L, v.odometerKm)
        assertEquals(1, store.visits.size)
    }

    @Test
    fun aScreenThatCoversTheStepsIsNoFailureAndTheUplinkStillRuns() {
        for (at in listOf("setTime", "getTrips")) {
            events.clear()
            store.visits.clear()
            val link = FakeLink(events, coverAt = at)
            var gotOdometer: Long? = null
            val v = VisitRunner(store, { 0L }, uplink = { _, st -> gotOdometer = st?.odometerKm; "MQTT ok" }).run(link, "AA:BB:CC:DD:EE:FF")
            assertTrue(v.ok, at)
            assertEquals(Texts.SCREEN_COVERS + "; MQTT ok", v.message)
            assertEquals(123_456L, v.odometerKm)
            assertEquals(123_456L, gotOdometer)
            assertFalse("merge" in events, "nothing is merged: the screen does it")
            assertEquals(listOf("close", "visit"), events.takeLast(2))
            assertEquals(1, store.visits.size)
        }
    }

    @Test
    fun aFailedOpenStillRecordsTheVisitAndClosesTheLink() {
        val link = FakeLink(events, failAt = "open")
        val v = VisitRunner(store, { 0L }).run(link, "AA:BB:CC:DD:EE:FF")

        assertEquals(listOf("open", "close", "visit"), events)
        assertFalse(v.ok)
        assertEquals(null, v.odometerKm)
    }

    @Test
    fun deadlineThrowsWhenTheBudgetIsSpent() {
        var now = 1000L
        val d = Deadline(25_000, { now })
        assertEquals(25_000L, d.remainingMs())
        now += 24_999
        assertEquals(1L, d.remainingMs())
        now += 1
        val e = assertFailsWith<LinkException> { d.remainingMs() }
        assertEquals(Texts.TIMEOUT, e.message)
    }

    @Test
    fun tripReaderReasonsGetGermanWording() {
        assertEquals("Fahrten unvollständig (Paket fehlt)", Texts.tripError("packet missing"))
        assertEquals("Fahrten vom Receiver abgebrochen", Texts.tripError("aborted by the receiver"))
        assertEquals(Texts.tripsFailed("x"), Texts.tripError("x"))
    }

    // A link that replays a script of samples, one per sample() call; the last one repeats.
    private class RideLink(private val events: MutableList<String>, private val samples: MutableList<LinkSample>, private val trips: List<Trip> = emptyList()) : ReceiverLink {
        var tripCalls = 0
        override fun open(): Status = status(1_000, true)
        override fun setTime(epochS: Long): Int = 1
        override fun getTrips(): List<Trip> { events.add("getTrips"); tripCalls++; return trips }
        override fun sample(): LinkSample = if (samples.size > 1) samples.removeAt(0) else samples[0]
        override fun rearm() { events.add("rearm") }
        override fun keepReconnecting(on: Boolean) { events.add("reconnect=$on") }
        override fun close() { events.add("close") }
    }

    private class RideStore(private val events: MutableList<String>, private val retries: Int = 0) : VisitStore {
        val visits = mutableListOf<Visit>()
        var evaluations = 0
        var rideTrips: List<Trip> = emptyList()
        override fun mergeTrips(receiver: String, incoming: List<Trip>, ignitionOn: Boolean?): Int { events.add("merge"); return incoming.size }
        override fun mergeForRide(receiver: String, incoming: List<Trip>, ignitionOn: Boolean?): Merged {
            events.add("evaluate")
            rideTrips = incoming
            return Merged(incoming.size, ++evaluations <= retries)
        }
        override fun addVisit(visit: Visit) { events.add("visit"); visits.add(visit) }
    }

    private fun on(n: Int = 1) = MutableList(n) { LinkSample(true, status(1_000, true), 1_000) }
    private fun off(n: Int = 1) = MutableList(n) { LinkSample(true, status(1_010, false), 1_000) }
    private fun gone() = LinkSample(false, null, Long.MAX_VALUE)

    private fun rideRunner(store: VisitStore, enabled: () -> Boolean = { true }, uplink: (String, Status?) -> String = { _, _ -> "" }): Pair<VisitRunner, () -> Long> {
        var mono = 0L
        val r = VisitRunner(store, { 0L }, uplink = uplink, rideOn = enabled, monoMs = { mono }, sleep = { mono += it })
        return r to { mono }
    }

    @Test
    fun withoutTheRideAlongTheOrderStaysAsBefore() {
        val s = RideStore(events)
        VisitRunner(s, { 0L }).run(RideLink(events, on()), "A")
        assertEquals(listOf("getTrips", "merge", "close", "visit"), events)
    }

    @Test
    fun theLinkIsHeldWhileTheIgnitionIsOnThenTripsAreDownloadedEvaluatedAndTheLinkClosed() {
        val s = RideStore(events)
        val uplinks = mutableListOf<Boolean?>()
        val samples = (on(30) + off(1)).toMutableList()
        val link = RideLink(events, samples, listOf(trip(1)))
        val (runner, mono) = rideRunner(s, uplink = { _, st -> uplinks.add(st?.ignitionOn); "" })
        val v = runner.run(link, "A")
        assertEquals(listOf("getTrips", "merge", "reconnect=true", "rearm", "getTrips", "evaluate", "reconnect=false", "close", "visit"), events)
        assertEquals(listOf<Boolean?>(true, false), uplinks, "one upload before the ride, one at the end with the newest Status")
        assertTrue(mono() >= 30_000, "it waited while the ignition was on")
        assertTrue(v.ok)
        assertEquals(false, v.ignitionOn)
        assertEquals(1_010L, v.odometerKm)
        assertTrue(v.message.contains("Ankunft ausgewertet"), v.message)
    }

    @Test
    fun theSsidIsReadAgainEvery20SecondsUntilItIsKnown() {
        val s = RideStore(events, retries = 2)
        val link = RideLink(events, off(1), listOf(trip(1)))
        val (runner, mono) = rideRunner(s)
        runner.run(link, "A")
        assertEquals(3, s.evaluations)
        assertTrue(mono() in 40_000..50_000, "two retries 20 s apart: ${mono()}")
    }

    @Test
    fun theRideEndsAfter3MinutesWhenTheSsidStaysHidden() {
        val s = RideStore(events, retries = 1_000)
        val link = RideLink(events, off(1), listOf(trip(1)))
        val (runner, mono) = rideRunner(s)
        val v = runner.run(link, "A")
        assertEquals(10, s.evaluations)
        assertTrue(mono() <= 200_000)
        assertTrue(v.ok)
        assertTrue(v.message.contains("Heimnetz nach 3 min nicht erkannt"), v.message)
    }

    @Test
    fun aDropWhileTheIgnitionIsOnIsReconnectedAndTheRideGoesOnToTheArrival() {
        val s = RideStore(events)
        val link = RideLink(events, (on(5) + List(40) { gone() } + on(2) + off(1)).toMutableList(), listOf(trip(1)))
        val (runner, mono) = rideRunner(s)
        val v = runner.run(link, "A")
        assertEquals(listOf("getTrips", "merge", "reconnect=true", "rearm", "getTrips", "evaluate", "reconnect=false", "close", "visit"), events)
        assertTrue(mono() >= 50_000, "it held through the drop: ${mono()}")
        assertTrue(v.message.contains("Ankunft ausgewertet"), v.message)
    }

    @Test
    fun aDropAfterTheIgnitionWentOffEndsTheRideWithoutADownload() {
        val link = RideLink(events, (off(1) + gone()).toMutableList())
        val v = rideRunner(RideStore(events)).first.run(link, "A")
        assertEquals(1, link.tripCalls)
        assertEquals(listOf("getTrips", "merge", "reconnect=true", "reconnect=false", "close", "visit"), events)
        assertTrue(v.ok)
        assertTrue(v.message.contains("Verbindung verloren"), v.message)
    }

    @Test
    fun aSessionThatGaveUpEndsTheRideEvenWithTheIgnitionOn() {
        val link = RideLink(events, (on(5) + LinkSample(false, null, Long.MAX_VALUE, gaveUp = true)).toMutableList())
        val (runner, mono) = rideRunner(RideStore(events))
        val v = runner.run(link, "A")
        assertTrue(mono() < 60_000)
        assertTrue(v.message.contains("Verbindung verloren"), v.message)
        assertEquals("reconnect=false", events[events.indexOf("close") - 1])
    }

    @Test
    fun aRideWhoseLinkNeverComesBackEndsAfterTheOutageLimit() {
        val link = RideLink(events, (on(2) + gone()).toMutableList())
        val (runner, mono) = rideRunner(RideStore(events))
        val v = runner.run(link, "A")
        assertEquals(1, link.tripCalls)
        assertTrue(mono() in 300_000..310_000, "${mono()}")
        assertTrue(v.message.contains("Verbindung verloren"), v.message)
        assertEquals(listOf("getTrips", "merge", "reconnect=true", "reconnect=false", "close", "visit"), events)
    }

    @Test
    fun theCapEndsTheRide() {
        val s = RideStore(events)
        val link = RideLink(events, on())
        val (runner, mono) = rideRunner(s)
        val v = runner.run(link, "A")
        assertEquals(1, link.tripCalls)
        assertTrue(mono() >= 6 * 3_600_000L)
        assertTrue(v.message.contains("Höchstdauer"), v.message)
    }

    @Test
    fun switchingTheRideOffEndsItAtOnce() {
        var enabled = true
        var polls = 0
        val link = object : ReceiverLink by RideLink(events, on()) {
            override fun sample(): LinkSample { if (++polls == 4) enabled = false; return LinkSample(true, status(1_000, true), 1_000) }
        }
        val v = rideRunner(RideStore(events), enabled = { enabled }).first.run(link, "A")
        assertEquals(4, polls)
        assertTrue(v.message.contains("abgeschaltet"), v.message)
    }

    @Test
    fun noRideWhenTheFirstStatusShowsTheIgnitionOffAndNoTripEndedRecently() {
        val link = object : ReceiverLink by RideLink(events, on()) {
            override fun open(): Status = status(1_000, false)
        }
        rideRunner(RideStore(events)).first.run(link, "A")
        assertEquals(listOf("getTrips", "merge", "close", "visit"), events)
    }

    @Test
    fun aVisitThatStartsWithTheIgnitionOffAfterAnArrivalEvaluatesTheTripsItJustDownloadedAndRetriesTheSsid() {
        val s = RideStore(events, retries = 1)
        val ended = trip(1, 1_000_000L, 1_000_000L + 600_000)
        val link = object : ReceiverLink by RideLink(events, off(1), listOf(ended)) {
            override fun open(): Status = status(1_010, false)
            override fun getTrips(): List<Trip> { events.add("getTrips"); return listOf(ended) }
        }
        var mono = 0L
        val v = VisitRunner(s, { 1_000_000L + 600_000 + 30_000 }, rideOn = { true }, monoMs = { mono }, sleep = { mono += it }).run(link, "A")
        assertEquals(listOf("getTrips", "merge", "reconnect=true", "evaluate", "evaluate", "reconnect=false", "close", "visit"), events.filter { it != "rearm" })
        assertEquals(listOf(ended), s.rideTrips)
        assertEquals(2, s.evaluations)
        assertTrue(v.ok)
        assertEquals(false, v.ignitionOn)
        assertTrue(v.message.contains("Ankunft ausgewertet"), v.message)
    }

    @Test
    fun aVisitThatStartsWithTheIgnitionOffDownloadsAgainOnlyWhenTheNewestTripWasStillOpen() {
        val s = RideStore(events)
        val ended = trip(1, 1_000_000L, 1_000_000L + 600_000)
        val openNow = trip(2, 1_000_000L + 700_000, null, open = true)
        val closed = trip(2, 1_000_000L + 700_000, 1_000_000L + 720_000)
        var calls = 0
        val link = object : ReceiverLink by RideLink(events, off(1)) {
            override fun open(): Status = status(1_010, false)
            override fun getTrips(): List<Trip> { events.add("getTrips"); return if (++calls == 1) listOf(ended, openNow) else listOf(ended, closed) }
        }
        var mono = 0L
        VisitRunner(s, { 1_000_000L + 600_000 + 30_000 }, rideOn = { true }, monoMs = { mono }, sleep = { mono += it }).run(link, "A")
        assertEquals(listOf("getTrips", "merge", "reconnect=true", "getTrips", "evaluate", "reconnect=false", "close", "visit"), events.filter { it != "rearm" })
        assertEquals(listOf(ended, closed), s.rideTrips, "the evaluation uses the newest download")
        assertTrue(mono in 3_000..5_000, "waited the 3 s repeat delay: $mono")
    }

    @Test
    fun aVisitThatStartsWithTheIgnitionOffLongAfterTheTripEndedDoesNotRide() {
        val ended = trip(1, 1_000_000L, 1_000_000L + 600_000)
        val link = object : ReceiverLink by RideLink(events, off(1), listOf(ended)) {
            override fun open(): Status = status(1_010, false)
        }
        VisitRunner(RideStore(events), { 1_000_000L + 600_000 + 3_600_000 }, rideOn = { true }).run(link, "A")
        assertEquals(listOf("getTrips", "merge", "close", "visit"), events)
    }

    @Test
    fun aFailedFinalDownloadEndsTheRideButNotTheVisit() {
        val link = object : ReceiverLink by RideLink(events, off(1)) {
            var n = 0
            override fun getTrips(): List<Trip> { if (++n == 2) throw LinkException("weg"); return emptyList() }
        }
        val v = rideRunner(RideStore(events)).first.run(link, "A")
        assertTrue(v.ok)
        assertTrue(v.message.contains("Fahrten nicht geladen"), v.message)
        assertFalse("evaluate" in events)
    }
}
