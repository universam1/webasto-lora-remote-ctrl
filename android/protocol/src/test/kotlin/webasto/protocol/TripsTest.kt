package webasto.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TripsTest {
    // Golden frames and expected values for the trip reader, fixed by the wire format in docs/ble.md; the vectors file has none.
    private val data0 = unhex("03002900000000f1536510ff53653ae2014ee2010c2a0000000000000000000000ffffffffffff03")
    private val data1 = unhex("03012b000000a077556594795565c8000064000014")
    private val end = unhex("02020200030000")

    private fun readAll(vararg frames: ByteArray): TripReader {
        val r = TripReader()
        for (f in frames) assertIs<TripFeed>(r.feed(f))
        return r
    }

    @Test
    fun parsesTwoChunksAndEnd() {
        val r = TripReader()
        assertIs<TripFeed.More>(r.feed(data0))
        assertIs<TripFeed.More>(r.feed(data1))
        assertIs<TripFeed.Done>(r.feed(end))
        val t = r.result()
        assertEquals(3, t.size)

        assertEquals(41L, t[0].id)
        assertEquals(123450, t[0].startKm)
        assertEquals(123470, t[0].endKm)
        assertEquals(20, t[0].km)
        assertTrue(t[0].dated && t[0].startHome)
        assertEquals(1700000000000L, t[0].startMs)
        assertEquals(1700003600000L, t[0].endMs)

        assertEquals(42L, t[1].id)
        assertNull(t[1].startKm); assertNull(t[1].endKm); assertNull(t[1].km)
        assertNull(t[1].startMs); assertNull(t[1].endMs)
        assertTrue(t[1].open && t[1].guess && !t[1].dated)

        assertEquals(43L, t[2].id)
        assertNull(t[2].km, "end km below start km")
        assertTrue(t[2].endHome && !t[2].startHome)
        assertEquals(1700100500000L, t[2].endMs)
    }

    @Test
    fun emptyListEndsWithZeroCounts() {
        val r = TripReader()
        assertIs<TripFeed.Done>(r.feed(unhex("02000000000000")))
        assertEquals(0, r.result().size)
    }

    @Test
    fun undatedTripHasNoEndTimeEvenWithEpoch() {
        val b = data0.copyOf(2 + 19)
        b[2 + 18] = 0
        val r = TripReader()
        r.feed(b)
        assertNull(r.result()[0].startMs)
        assertNull(r.result()[0].endMs)
    }

    @Test
    fun errors() {
        assertIs<TripFeed.Error>(TripReader().feed(ByteArray(1)), "too short")
        assertIs<TripFeed.Error>(TripReader().feed(data1), "first seq must be 0")
        val r = readAll(data0)
        assertIs<TripFeed.Error>(r.feed(end.copyOf().also { it[1] = 2 }), "seq gap")
        assertIs<TripFeed.Error>(TripReader().feed(data0.copyOf(data0.size - 1)), "partial trip")
        assertIs<TripFeed.Error>(TripReader().feed(byteArrayOf(0, 0, 1, 2)), "kind 0 header is not a trip packet")
        assertIs<TripFeed.Error>(TripReader().feed(byteArrayOf(1, 0)), "kind 1")
        assertIs<TripFeed.Error>(TripReader().feed(byteArrayOf(9, 0)), "unknown kind")

        fun endAfterAll(e: ByteArray) = readAll(data0, data1).feed(e)
        assertIs<TripFeed.Error>(endAfterAll(unhex("020202000300")), "end too short")
        assertIs<TripFeed.Error>(endAfterAll(unhex("02020200030001")), "end status cut short")
        assertIs<TripFeed.Error>(endAfterAll(unhex("02020300030000")), "chunk count")
        assertIs<TripFeed.Error>(endAfterAll(unhex("02020200040000")), "trip count")
        assertIs<TripFeed.Done>(endAfterAll(end))
    }
}
