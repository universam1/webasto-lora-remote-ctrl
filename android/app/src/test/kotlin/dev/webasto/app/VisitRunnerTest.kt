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

    override fun mergeTrips(receiver: String, incoming: List<Trip>): Int {
        events.add("merge")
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
    fun tripReaderReasonsGetTheWordingOfThePwa() {
        assertEquals("Fahrten unvollständig (Paket fehlt)", Texts.tripError("packet missing"))
        assertEquals("Fahrten vom Receiver abgebrochen", Texts.tripError("aborted by the receiver"))
        assertEquals(Texts.tripsFailed("x"), Texts.tripError("x"))
    }
}
