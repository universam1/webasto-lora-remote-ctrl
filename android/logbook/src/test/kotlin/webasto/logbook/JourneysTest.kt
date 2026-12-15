package webasto.logbook

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JourneysTest {
    private val min = 60_000L
    private val t0 = 1_700_000_000_000L

    @Test
    fun shortPauseJoinsTrips() {
        val a = trip(1, t0, t0 + 20 * min, startKm = 1000, endKm = 1010)
        val b = trip(2, t0 + 40 * min, t0 + 60 * min, startKm = 1010, endKm = 1030)
        val j = Journeys.merge(listOf(b, a)).single()
        assertEquals(t0, j.startMs)
        assertEquals(t0 + 60 * min, j.endMs)
        assertEquals(1000, j.startKm)
        assertEquals(1030, j.endKm)
        assertEquals(30, j.km)
        assertEquals(2, j.trips)
        assertEquals(t0 / 1000, j.id)
    }

    @Test
    fun pauseOfThirtyMinutesSplits() {
        val a = trip(1, t0, t0 + 20 * min, startKm = 1000, endKm = 1010)
        val b = trip(2, t0 + 50 * min, t0 + 60 * min, startKm = 1010, endKm = 1020)
        assertEquals(2, Journeys.merge(listOf(a, b)).size)
    }

    @Test
    fun stopAtHomeSplitsEvenWithShortPause() {
        val a = trip(1, t0, t0 + 20 * min, startKm = 1000, endKm = 1010, endHome = true)
        val b = trip(2, t0 + 25 * min, t0 + 40 * min, startKm = 1010, endKm = 1020)
        val js = Journeys.merge(listOf(a, b))
        assertEquals(2, js.size)
        assertTrue(js[0].endHome)
    }

    @Test
    fun departureFromHomeSplits() {
        val a = trip(1, t0, t0 + 20 * min, startKm = 1000, endKm = 1010)
        val b = trip(2, t0 + 25 * min, t0 + 40 * min, startKm = 1010, endKm = 1020, startHome = true)
        assertEquals(2, Journeys.merge(listOf(a, b)).size)
    }

    @Test
    fun openUndatedAndEndlessTripsAreLeftOut() {
        val ok = trip(1, t0, t0 + 20 * min, startKm = 1, endKm = 2)
        val open = trip(2, t0 + 30 * min, null, open = true, startKm = 2)
        val undated = trip(3, null, null, startKm = 5, endKm = 6)
        val js = Journeys.merge(listOf(ok, open, undated))
        assertEquals(1, js.size)
        assertEquals(1, js[0].km)
    }

    @Test
    fun kmFallsBackToTheSumWhenTheOdometerIsMissing() {
        val a = trip(1, t0, t0 + 10 * min, startKm = null, endKm = null)
        assertNull(Journeys.merge(listOf(a)).single().km)
        val b = trip(2, t0 + 11 * min, t0 + 20 * min, startKm = 10, endKm = 15)
        assertEquals(5, Journeys.merge(listOf(a, b)).single().km)
    }

    @Test
    fun finalWhenAtHomeOrAfterThePause() {
        val a = trip(1, t0, t0 + 20 * min, startKm = 1, endKm = 2)
        val j = Journeys.merge(listOf(a)).single()
        assertFalse(Journeys.final(j, t0 + 40 * min))
        assertTrue(Journeys.final(j, t0 + 50 * min))
        val h = Journeys.merge(listOf(trip(1, t0, t0 + 20 * min, startKm = 1, endKm = 2, endHome = true))).single()
        assertTrue(Journeys.final(h, t0 + 21 * min))
    }

    @Test
    fun emptyInput() {
        assertTrue(Journeys.merge(emptyList()).isEmpty())
    }

    @Test
    fun anOpenTripThatCouldJoinBlocksTheJourney() {
        val a = trip(1, t0, t0 + 10 * min, startKm = 1, endKm = 2)
        val open = trip(2, t0 + 20 * min, null, open = true, startKm = 2)
        assertEquals(0, Journeys.finals(listOf(a, open), t0 + 100 * min).size)
        assertEquals(1, Journeys.finals(listOf(a), t0 + 100 * min).size)
        val home = trip(1, t0, t0 + 10 * min, startKm = 1, endKm = 2, endHome = true)
        assertEquals(1, Journeys.finals(listOf(home, open), t0 + 100 * min).size)
        val later = trip(3, t0 + 90 * min, null, open = true, startKm = 5)
        assertEquals(1, Journeys.finals(listOf(a, later), t0 + 100 * min).size)
    }
}
