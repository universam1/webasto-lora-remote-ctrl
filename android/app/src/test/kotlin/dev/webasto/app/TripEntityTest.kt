package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TripEntityTest {
    @Test
    fun datedTripRoundTrips() {
        val t = trip(7, startHome = true, endHome = true)
        val e = t.toEntity("AA:BB:CC:DD:EE:FF")
        assertEquals(t.startMs, e.startMs)
        assertEquals("AA:BB:CC:DD:EE:FF", e.receiver)
        same(t, e.toTrip())
    }

    @Test
    fun undatedTripKeepsASentinelKeyAndComesBackWithoutTime() {
        val t = trip(8, startMs = null, endMs = null)
        val e = t.toEntity("AA:BB:CC:DD:EE:FF")
        assertEquals(NO_START, e.startMs)
        val back = e.toTrip()
        assertNull(back.startMs)
        same(t, back)
    }

    @Test
    fun openTripWithUnknownKmRoundTrips() {
        val t = trip(9, endMs = null, endKm = null, open = true, guess = true)
        val back = t.toEntity("AA:BB:CC:DD:EE:FF").toTrip()
        assertNull(back.km)
        assertNull(back.endKm)
        assertNull(back.endMs)
        same(t, back)
    }

    @Test
    fun visitMapsToItsEntity() {
        val v = Visit("AA:BB:CC:DD:EE:FF", 5L, 100L, false, true, "ok").toEntity()
        assertEquals(0L, v.id)
        assertEquals(listOf<Any?>("AA:BB:CC:DD:EE:FF", 5L, 100L, false, true, "ok"),
            listOf(v.receiver, v.timeMs, v.odometerKm, v.ignitionOn, v.ok, v.message))
    }
}
