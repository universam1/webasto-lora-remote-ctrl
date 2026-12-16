package webasto.protocol

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Mirrors the tick and picking cases of pwa/test/charts.test.js; the time zone is pinned.
class ChartMathTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private fun at(zone: ZoneId, y: Int, mo: Int, d: Int, h: Int, mi: Int = 0) =
        LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun niceTicksGivesRoundValuesCoveringTheRange() {
        val a = niceTicks(3.2, 21.7, 4)
        assertEquals(listOf(0.0, 5.0, 10.0, 15.0, 20.0, 25.0), a.ticks)
        assertTrue(a.min <= 3.2 && a.max >= 21.7)
        val b = niceTicks(0.0, 5.2, 4)
        assertEquals(listOf(0.0, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0).take(b.ticks.size), b.ticks)
        assertTrue(b.max >= 5.2)
        val c = niceTicks(11.8, 12.9, 4)
        assertTrue(c.ticks.all { Math.abs(it * 10 - Math.round(it * 10)) < 1e-9 }, "no float noise: ${c.ticks}")
    }

    @Test
    fun niceTicksOfTheFixedChartRanges() {
        assertEquals(listOf(11.0, 12.0, 13.0, 14.0, 15.0), niceTicks(11.5, 14.5, 4).ticks)
        assertEquals(listOf(0.0, 1.0, 2.0, 3.0, 4.0, 5.0), niceTicks(0.0, 5.0, 4).ticks)
        assertEquals(listOf(0.0, 20.0, 40.0, 60.0, 80.0, 100.0), niceTicks(0.0, 100.0, 4).ticks)
        assertEquals(listOf(0.0, 100.0, 200.0, 300.0), niceTicks(0.0, 300.0, 3).ticks)
    }

    @Test
    fun niceTicksHandlesAFlatRangeAndBadInput() {
        val a = niceTicks(5.0, 5.0, 4)
        assertTrue(a.min < 5 && a.max > 5)
        assertTrue(niceTicks(Double.NaN, Double.NaN).ticks.size >= 2)
        assertTrue(niceTicks(-3.0, 4.0, 4).ticks.contains(0.0))
    }

    @Test
    fun timeTicksLandOnRoundLocalTimesAndRespectTheMaxCount() {
        val t1 = at(berlin, 2026, 1, 1, 14, 7)
        val t0 = t1 - 30 * 60000
        val r = timeTicks(t0, t1, 5, berlin)
        assertTrue(r.ticks.size in 2..6)
        for (t in r.ticks) {
            assertTrue(t in t0..t1)
            assertEquals(0, Instant.ofEpochMilli(t).atZone(berlin).minute % r.stepMin)
        }
        val day = timeTicks(t1 - 24 * 3600000, t1, 5, berlin)
        assertTrue(day.ticks.size <= 6)
        for (t in day.ticks) assertEquals(0, Instant.ofEpochMilli(t).atZone(berlin).minute)
    }

    @Test
    fun timeTicksOfASevenAndThirtyDayWindowStayReadable() {
        val t1 = at(berlin, 2026, 1, 20, 14, 7)
        val week = timeTicks(t1 - 7L * 24 * 3600000, t1, 5, berlin)
        val month = timeTicks(t1 - 30L * 24 * 3600000, t1, 5, berlin)
        assertTrue(week.ticks.size <= 5, "7 d: ${week.ticks.size}")
        assertTrue(month.ticks.size <= 5, "30 d: ${month.ticks.size}")
        assertTrue(week.stepMin >= 1440 && month.stepMin >= 1440)
        for (t in week.ticks + month.ticks) assertEquals(0, Instant.ofEpochMilli(t).atZone(berlin).hour)
    }

    @Test
    fun timeTicksStayOnTheClockGridAcrossAChangeOfTheUtcOffset() {
        // 2026-03-29 02:00 is skipped in Berlin; 12 h steps before and after the change are still 00:00 and 12:00
        val t1 = at(berlin, 2026, 3, 30, 13)
        val ticks = timeTicks(at(berlin, 2026, 3, 28, 1), t1, 5, berlin)
        assertEquals(720, ticks.stepMin)
        for (t in ticks.ticks) {
            val z = Instant.ofEpochMilli(t).atZone(berlin)
            assertEquals(0, z.minute); assertEquals(0, z.hour % 12, "tick at ${z.toLocalDateTime()}")
        }
        assertEquals(5, ticks.ticks.size)
    }

    @Test
    fun extentOnlyLooksAtVisibleKnownValues() {
        val s = listOf(ChartPoint(0, 100.0), ChartPoint(10, 5.0), ChartPoint(20, null), ChartPoint(30, 9.0), ChartPoint(99, -50.0))
        val e = extent(listOf(s), 5, 40)!!
        assertEquals(listOf(5.0, 9.0), listOf(e.min, e.max))
        assertNull(extent(listOf(listOf(ChartPoint(1, null))), 0, 10))
    }

    @Test
    fun nearestIndexPicksTheClosestPoint() {
        val d = listOf(ChartPoint(0, 1.0), ChartPoint(10, 1.0), ChartPoint(20, 1.0))
        assertEquals(0, nearestIndex(d, -5.0))
        assertEquals(1, nearestIndex(d, 12.0))
        assertEquals(2, nearestIndex(d, 16.0))
        assertEquals(2, nearestIndex(d, 99.0))
        assertEquals(-1, nearestIndex(emptyList(), 1.0))
    }
}
