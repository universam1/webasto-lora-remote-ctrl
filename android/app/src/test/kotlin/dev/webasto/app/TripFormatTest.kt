package dev.webasto.app

import java.time.ZoneId
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

class TripFormatTest {
    private val f = TripFormat(ZoneId.of("UTC"), Locale.GERMANY)

    @Test
    fun rowsHaveTitleDistanceAndDetail() {
        val t = trip(1, startMs = 1_700_000_000_000L, endMs = 1_700_000_600_000L, startKm = 12_345, endKm = 12_360, startHome = true)
        assertEquals("14.11.2023 22:13 bis 22:23", f.title(t))
        assertEquals("15 km", f.distance(t))
        assertEquals("12.345 → 12.360 km, ab Zuhause", f.detail(t))
    }

    @Test
    fun openUndatedAndUnknownTrips() {
        assertEquals("14.11.2023 22:13, unterwegs", f.title(trip(2, endMs = null, endKm = null, open = true)))
        assertEquals("Zeit unbekannt", f.title(trip(3, startMs = null)))
        val unknown = trip(4, startKm = null, endKm = null, guess = true, endHome = true)
        assertEquals("?", f.distance(unknown))
        assertEquals("? → ? km, Ankunft geschätzt, zu Hause angekommen", f.detail(unknown))
        assertEquals("14.11.2023 22:13 bis ?", f.title(trip(5, endMs = null)))
    }

    @Test
    fun summaryCountsTripsAndKm() {
        assertEquals("2 Fahrten, 25 km", f.summary(listOf(trip(1), trip(2, endKm = 1015))))
    }

    @Test
    fun dayGroupsTimesAndDuration() {
        val t = trip(1, startMs = 1_700_000_000_000L, endMs = 1_700_000_600_000L)
        assertEquals("Dienstag, 14. November 2023", f.heading(t))
        assertEquals(f.dayKey(t), f.dayKey(trip(2, startMs = 1_700_001_000_000L)))
        assertEquals("22:13 bis 22:23", f.times(t))
        assertEquals("10 min", f.duration(t))
        assertEquals("1 h 5 min", f.duration(trip(3, startMs = 1_700_000_000_000L, endMs = 1_700_003_900_000L)))
        assertEquals("ab 22:13, unterwegs", f.times(trip(4, endMs = null, open = true)))
        assertEquals(null, f.duration(trip(5, endMs = null, open = true)))
        assertEquals(null, f.dayKey(trip(6, startMs = null)))
        assertEquals("Zeit unbekannt", f.heading(trip(6, startMs = null)))
    }
}
