package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import webasto.logbook.Journey
import webasto.protocol.Trip

class JourneyUploaderTest {
    private val min = 60_000L
    private val t0 = 1_700_000_000_000L

    private class Store(val trips: List<Trip>) : UploadStore {
        val done = mutableSetOf<Long>()
        override fun trips(receiver: String) = trips
        override fun uploaded(receiver: String, target: String) = done.toSet()
        override fun markUploaded(receiver: String, target: String, journeyId: Long) { done.add(journeyId) }
    }

    private class Sink(var failAt: Int = -1) : JourneySink {
        override val name = "nextcloud"
        val sent = mutableListOf<Long>()
        override fun push(j: Journey) {
            if (sent.size == failAt) error("offline")
            sent.add(j.id)
        }
    }

    // Two journeys one hour apart, then one that is still joinable.
    private val trips = listOf(
        trip(1, t0, t0 + 10 * min),
        trip(2, t0 + 100 * min, t0 + 110 * min),
        trip(3, t0 + 200 * min, t0 + 210 * min),
    )

    @Test
    fun sendsFinalJourneysOnceInOrder() {
        val store = Store(trips)
        val sink = Sink()
        val r = JourneyUploader(store, sink, { t0 + 300 * min }).run("rx")
        assertEquals(3, r.sent)
        assertEquals(listOf(t0 / 1000, (t0 + 100 * min) / 1000, (t0 + 200 * min) / 1000), sink.sent)
        assertNull(r.error)
        val again = JourneyUploader(store, sink, { t0 + 300 * min }).run("rx")
        assertEquals(0, again.sent)
        assertEquals(3, sink.sent.size)
    }

    @Test
    fun theNewestJourneyWaitsForThePause() {
        val sink = Sink()
        val r = JourneyUploader(Store(trips), sink, { t0 + 215 * min }).run("rx")
        assertEquals(2, r.sent)
        assertEquals(2, sink.sent.size)
    }

    @Test
    fun aFailureStopsAndKeepsTheRestPending() {
        val store = Store(trips)
        val sink = Sink(failAt = 1)
        val r = JourneyUploader(store, sink, { t0 + 300 * min }).run("rx")
        assertEquals(1, r.sent)
        assertEquals(2, r.pending)
        assertEquals("offline", r.error)
        assertEquals(setOf(t0 / 1000), store.done)
        sink.failAt = -1
        assertEquals(2, JourneyUploader(store, sink, { t0 + 300 * min }).run("rx").sent)
    }
}
