package webasto.logbook

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TripMergeTest {
    @Test
    fun emptyInputs() {
        assertTrue(TripMerge.merge(emptyList(), emptyList()).isEmpty())
        val a = trip(1, 1000)
        assertEquals(listOf(a), TripMerge.merge(emptyList(), listOf(a)))
        assertEquals(listOf(a), TripMerge.merge(listOf(a), emptyList()))
    }

    @Test
    fun mergeTwiceChangesNothing() {
        val stored = listOf(trip(1, 1000, 2000, startKm = 10, endKm = 20), trip(2, 3000, open = true, startKm = 20))
        val incoming = listOf(trip(2, 3000, 4000, startKm = 20, endKm = 25), trip(3, 5000, open = true))
        val once = TripMerge.merge(stored, incoming)
        val twice = TripMerge.merge(once, incoming)
        assertEquals(3, once.size)
        assertEquals(once.map { it.id }, twice.map { it.id })
        assertEquals(once.map { it.endMs }, twice.map { it.endMs })
        assertEquals(once.map { it.open }, twice.map { it.open })
    }

    @Test
    fun openTripBecomesClosedAndGetsKm() {
        val stored = listOf(trip(7, 1000, open = true, startKm = 100))
        val r = TripMerge.merge(stored, listOf(trip(7, 1000, 9000, startKm = 100, endKm = 112)))
        assertEquals(1, r.size)
        assertFalse(r[0].open)
        assertEquals(9000L, r[0].endMs)
        assertEquals(12, r[0].km)
    }

    @Test
    fun tripDroppedByReceiverStays() {
        val old = trip(1, 1000, 2000)
        val r = TripMerge.merge(listOf(old, trip(2, 3000, 4000)), listOf(trip(2, 3000, 4000), trip(3, 5000, 6000)))
        assertEquals(listOf(1L, 2L, 3L), r.map { it.id })
        assertEquals(old, r[0])
    }

    @Test
    fun idRestartAfterEraseKeepsBoth() {
        val before = trip(1, 1_000_000, 2_000_000)
        val after = trip(1, 9_000_000, 9_500_000)
        val r = TripMerge.merge(listOf(before), listOf(after))
        assertEquals(2, r.size)
        assertEquals(listOf(1_000_000L, 9_000_000L), r.map { it.startMs })
        // A repeat of the same list still matches the right copy.
        val again = TripMerge.merge(r, listOf(after))
        assertEquals(2, again.size)
    }

    @Test
    fun undatedBecomesDated() {
        val r = TripMerge.merge(listOf(trip(5, null, open = true, startKm = 1)), listOf(trip(5, 4000, 5000, startKm = 1, endKm = 3)))
        assertEquals(1, r.size)
        assertTrue(r[0].dated)
        assertEquals(4000L, r[0].startMs)
        assertEquals(5000L, r[0].endMs)
    }

    @Test
    fun storedDatedKeepsTimesWhenIncomingUndated() {
        val r = TripMerge.merge(listOf(trip(5, 4000, open = true, startKm = 1)), listOf(trip(5, null, startKm = 1, endKm = 9)))
        assertEquals(1, r.size)
        assertTrue(r[0].dated)
        assertEquals(4000L, r[0].startMs)
        assertNull(r[0].endMs)
        assertFalse(r[0].open)
        assertEquals(8, r[0].km)
    }

    @Test
    fun storedDatedEndKeptWhenIncomingUndated() {
        val r = TripMerge.merge(listOf(trip(5, 4000, 6000)), listOf(trip(5, null)))
        assertEquals(6000L, r[0].endMs)
    }

    @Test
    fun sortedByIdThenStart() {
        val r = TripMerge.merge(
            listOf(trip(9, 100), trip(2, 900)),
            listOf(trip(2, 500), trip(1, 700), trip(9, 50)),
        )
        assertEquals(listOf(1L to 700L, 2L to 500L, 2L to 900L, 9L to 50L, 9L to 100L), r.map { it.id to it.startMs })
    }

    @Test
    fun idAbove32BitSortsNumerically() {
        val r = TripMerge.merge(listOf(trip(4_000_000_000L, 1)), listOf(trip(3, 2)))
        assertEquals(listOf(3L, 4_000_000_000L), r.map { it.id })
    }
}
