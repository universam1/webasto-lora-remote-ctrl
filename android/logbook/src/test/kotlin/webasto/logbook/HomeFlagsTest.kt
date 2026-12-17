package webasto.logbook

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HomeFlagsTest {
    private val now = 10_000_000L
    private val min = 60_000L
    private fun home(ignition: Boolean? = false, onHome: Boolean = true, at: Long = now) = HomeContext(at, onHome, ignition)

    @Test
    fun closedTripThatEndedInsideTheWindowGetsTheEndFlag() {
        val t = trip(1, now - 20 * min, now - 2 * min)
        val r = HomeFlags.mark(listOf(t), home())
        assertTrue(r.trips[0].endHome)
        assertFalse(r.trips[0].startHome)
        assertEquals(1, r.changed)
    }

    @Test
    fun windowEdges() {
        val on = trip(1, now - 30 * min, now - 5 * min)
        val late = trip(2, now - 30 * min, now - 5 * min - 1)
        val r = HomeFlags.mark(listOf(on), home()).trips
        assertTrue(r[0].endHome, "exactly 5 minutes old counts")
        assertFalse(HomeFlags.mark(listOf(late), home()).trips[0].endHome, "one millisecond older does not")
        assertTrue(HomeFlags.mark(listOf(late), home(), windowMs = 10 * min).trips[0].endHome)
    }

    @Test
    fun aDeviceClockAheadOfThePhoneByUpTo90SecondsStillCounts() {
        val ahead = trip(1, now - 30 * min, now + 90_000)
        val tooFar = trip(2, now - 30 * min, now + 90_001)
        assertTrue(HomeFlags.mark(listOf(ahead), home()).trips[0].endHome)
        assertFalse(HomeFlags.mark(listOf(tooFar), home()).trips[0].endHome)
        val startAhead = trip(3, now + 90_000, open = true)
        val startTooFar = trip(3, now + 90_001, open = true)
        assertTrue(HomeFlags.mark(listOf(startAhead), home(true)).trips[0].startHome)
        assertFalse(HomeFlags.mark(listOf(startTooFar), home(true)).trips[0].startHome)
    }

    @Test
    fun onlyTheNewestClosedTripInTheWindowGetsTheEndFlag() {
        val older = trip(1, now - 10 * min, now - 4 * min)
        val newer = trip(2, now - 3 * min, now - min)
        val r = HomeFlags.mark(listOf(older, newer), home())
        assertFalse(r.trips[0].endHome)
        assertTrue(r.trips[1].endHome)
        assertEquals(1, r.changed)
        val reversed = HomeFlags.mark(listOf(newer, older), home()).trips
        assertTrue(reversed[0].endHome)
        assertFalse(reversed[1].endHome)
    }

    @Test
    fun anOpenTripIsNeverTheNewestClosedTrip() {
        val closed = trip(1, now - 10 * min, now - 4 * min)
        val open = trip(2, now - 3 * min, open = true)
        val r = HomeFlags.mark(listOf(closed, open), home(ignition = true)).trips
        assertTrue(r[0].endHome)
        assertTrue(r[1].startHome)
        assertFalse(r[1].endHome)
    }

    @Test
    fun startEdges() {
        val on = trip(1, now - 5 * min, open = true)
        val late = trip(1, now - 5 * min - 1, open = true)
        assertTrue(HomeFlags.mark(listOf(on), home(true)).trips[0].startHome)
        assertFalse(HomeFlags.mark(listOf(late), home(true)).trips[0].startHome)
    }

    @Test
    fun openTripGetsTheStartFlagAndNoEndFlag() {
        val r = HomeFlags.mark(listOf(trip(5, now - 40_000, open = true)), home(ignition = true)).trips[0]
        assertTrue(r.startHome)
        assertFalse(r.endHome)
    }

    @Test
    fun openTripWithEndTimeNeverGetsTheEndFlag() {
        val r = HomeFlags.mark(listOf(trip(5, now - 10 * min, now - min, open = true)), home(ignition = true)).trips[0]
        assertFalse(r.endHome)
    }

    @Test
    fun startNeedsTheIgnitionOn() {
        val t = trip(5, now - 40_000, open = true)
        assertFalse(HomeFlags.mark(listOf(t), home(ignition = false)).trips[0].startHome)
        assertFalse(HomeFlags.mark(listOf(t), home(ignition = null)).trips[0].startHome)
    }

    @Test
    fun startGoesOnlyToTheNewestTrip() {
        val older = trip(1, now - 4 * min, now - 3 * min, open = true)
        val newest = trip(2, now - 40_000, open = true)
        val r = HomeFlags.mark(listOf(older, newest), home(ignition = true)).trips
        assertFalse(r[0].startHome)
        assertTrue(r[1].startHome)
    }

    @Test
    fun aClosedNewestTripNeverGetsTheStartFlag() {
        val r = HomeFlags.mark(listOf(trip(1, now - 4 * min, now - 3 * min)), home(ignition = true)).trips[0]
        assertFalse(r.startHome)
        assertTrue(r.endHome)
    }

    @Test
    fun anOpenTripThatIsNotTheNewestGetsNoStartFlag() {
        val oldOpen = trip(1, now - 4 * min, open = true)
        val newClosed = trip(2, now - 2 * min, now - min)
        val r = HomeFlags.mark(listOf(oldOpen, newClosed), home(ignition = true)).trips
        assertFalse(r[0].startHome)
        assertFalse(r[1].startHome)
    }

    @Test
    fun arrivalWithIgnitionOffGetsNoStartFlag() {
        val r = HomeFlags.mark(listOf(trip(1, now - 4 * min, now - 3 * min)), home(ignition = false)).trips[0]
        assertFalse(r.startHome)
        assertTrue(r.endHome)
    }

    @Test
    fun alreadyMarkedTripsStayTheSameObjects() {
        val t = trip(1, now - 4 * min, now - 3 * min, startHome = true, endHome = true)
        val r = HomeFlags.mark(listOf(t), home(ignition = true))
        assertSame(t, r.trips[0])
        assertEquals(0, r.changed)
    }

    @Test
    fun notOnTheHomeNetworkChangesNothing() {
        val t = trip(1, now - 4 * min, now - 3 * min)
        val r = HomeFlags.mark(listOf(t), home(ignition = true, onHome = false))
        assertSame(t, r.trips[0])
        assertEquals(0, r.changed)
    }

    @Test
    fun featureOffOrNoReadingChangesNothing() {
        val t = trip(1, now - 4 * min, now - 3 * min)
        assertSame(t, HomeFlags.mark(listOf(t), null).trips[0])
    }

    @Test
    fun undatedAndArrivalLessTripsAreSkipped() {
        val undated = trip(1)
        val noArrival = trip(2, now - min)
        val r = HomeFlags.mark(listOf(undated, noArrival), home(ignition = false)).trips
        assertSame(undated, r[0])
        assertSame(noArrival, r[1])
        assertFalse(HomeFlags.mark(listOf(undated), home(ignition = true)).trips[0].startHome)
    }

    @Test
    fun anOldTripThatNobodySawStaysUnflagged() {
        val r = HomeFlags.mark(listOf(trip(1, now - 3_600_000, now - 3_000_000)), home(ignition = true)).trips[0]
        assertFalse(r.startHome)
        assertFalse(r.endHome)
    }

    @Test
    fun duplicateDownloadKeepsTheFlagsThroughTheMerge() {
        val first = TripMerge.merge(emptyList(), listOf(trip(1, now - 4 * min, now - 3 * min)))
        val marked = HomeFlags.mark(first, home()).trips
        assertTrue(marked[0].endHome)
        // The receiver sends the same trip again with flags 0, from somewhere else.
        val again = TripMerge.merge(marked, listOf(trip(1, now - 4 * min, now - 3 * min)))
        assertTrue(again[0].endHome)
        val later = HomeFlags.mark(again, home(onHome = false, at = now + 3600_000))
        assertTrue(later.trips[0].endHome)
        assertEquals(0, later.changed)
    }

    @Test
    fun flagsSurviveWhenAnOpenTripCloses() {
        val open = trip(1, now - 40_000, open = true)
        val stored = HomeFlags.mark(listOf(open), home(ignition = true)).trips
        assertTrue(stored[0].startHome)
        val closed = TripMerge.merge(stored, listOf(trip(1, now - 40_000, now + 20 * min)))
        assertTrue(closed[0].startHome)
        assertFalse(closed[0].open)
    }

    @Test
    fun flagsSurviveAnUndatedCopyOfADatedTrip() {
        val stored = listOf(trip(1, now - 4 * min, now - 3 * min, startHome = true, endHome = true))
        val r = TripMerge.merge(stored, listOf(trip(1)))
        assertEquals(1, r.size)
        assertTrue(r[0].startHome && r[0].endHome)
        assertEquals(now - 4 * min, r[0].startMs)
    }

    @Test
    fun journeysSplitAtTheFlagsTheAppSet() {
        // Two trips 10 minutes apart: one journey, until the app marks the first as arrived at home.
        val trips = listOf(trip(1, now - 60 * min, now - 40 * min), trip(2, now - 30 * min, now - 20 * min))
        assertEquals(1, Journeys.merge(trips).size)
        val marked = HomeFlags.mark(trips, home(at = now - 40 * min + 2 * min)).trips
        val j = Journeys.merge(marked)
        assertEquals(2, j.size)
        assertTrue(j[0].endHome)
        assertFalse(j[1].endHome)
    }

    @Test
    fun csvCarriesTheFlags() {
        val t = trip(1, now - 4 * min, now - 3 * min)
        val flagged = HomeFlags.mark(listOf(t), home(ignition = true)).trips
        assertTrue(TripCsv.format(flagged).trimEnd().endsWith(";0;1"))
    }

    @Test
    fun arrivedRecentlyNeedsAClosedTripThatEndedInsideTheWindow() {
        assertTrue(HomeFlags.arrivedRecently(listOf(trip(1, now - 10 * min, now - 2 * min)), now))
        assertTrue(HomeFlags.arrivedRecently(listOf(trip(1, now - 10 * min, now + 60_000)), now))
        assertFalse(HomeFlags.arrivedRecently(listOf(trip(1, now - 30 * min, now - 6 * min)), now))
        assertFalse(HomeFlags.arrivedRecently(listOf(trip(1, now - 10 * min, now - 2 * min, open = true)), now))
        assertFalse(HomeFlags.arrivedRecently(emptyList(), now))
    }

    @Test
    fun ssidCleanupAndMatch() {
        assertEquals("HomeNet", HomeFlags.cleanSsid("\"HomeNet\""))
        assertEquals("HomeNet", HomeFlags.cleanSsid("HomeNet"))
        assertNull(HomeFlags.cleanSsid("<unknown ssid>"))
        assertNull(HomeFlags.cleanSsid("\"\""))
        assertNull(HomeFlags.cleanSsid(null))
        assertTrue(HomeFlags.matches("HomeNet", "HomeNet"))
        assertTrue(HomeFlags.matches(" HomeNet ", "HomeNet"))
        assertFalse(HomeFlags.matches("HomeNet", "homenet"))
        assertFalse(HomeFlags.matches("", "HomeNet"))
        assertFalse(HomeFlags.matches("HomeNet", null))
    }
}
