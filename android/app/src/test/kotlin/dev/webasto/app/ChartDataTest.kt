package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import webasto.protocol.HistorySample

class ChartDataTest {
    private val t0 = 1_767_268_800_000L
    private fun bundle(s: List<HistorySample>, t1: Long = t0 + 3_600_000, width: Double = 320.0) = buildBundle(s, t0, t1, width) { it }

    @Test
    fun theSixSeriesAndTheirScales() {
        val s = listOf(
            HistorySample(t0, phase = 2, powerW = 4500, fuelUsedMl = 10, interior = 18.5, outside = 4.0, coolant = 70.0, targetC = 21, starterMv = 12600, boardMv = 13300, pvW = 40, yieldWh = 100),
            HistorySample(t0 + 5000, phase = 2, powerW = 4000, fuelUsedMl = 20, interior = 18.6, yieldWh = 120),
        )
        val b = bundle(s)
        assertEquals(listOf("interior", "outside", "coolant", "targetC"), b.temp.map { it.key })
        assertEquals(listOf(18.5, 18.6), b.temp[0].data.map { it.v })
        assertEquals(listOf(21.0, null), b.temp[3].data.map { it.v })
        assertTrue(b.temp[3].dash)
        assertEquals(listOf(4.5, 4.0), b.power.single().data.map { it.v })
        assertTrue(b.power.single().area)
        assertEquals(listOf(12.6, null), b.battery[0].data.map { it.v })
        assertEquals(listOf(13.3, null), b.battery[1].data.map { it.v })
        assertEquals(listOf(40.0, null), b.solar.single().data.map { it.v })
        assertEquals(120, b.yieldWh, "the newest known yield")
        assertEquals(20, b.fuel.totalMl)
        assertEquals(1, b.bands.size)
    }

    @Test
    fun withoutSolarValuesThereIsNoYield() {
        assertNull(bundle(listOf(HistorySample(t0, phase = 1))).yieldWh)
        assertNull(bundle(emptyList()).yieldWh)
    }

    @Test
    fun gapFlagsAndPeriodsReachTheChartPoints() {
        val p = bundle(listOf(HistorySample(t0, interior = 1.0, gap = true, periodMs = 240000))).temp[0].data.single()
        assertEquals(listOf(t0, 1.0, true, 240000L), listOf(p.tMs, p.v, p.gap, p.periodMs))
    }

    @Test
    fun longSeriesAreThinnedToOneBucketPerTwoPixels() {
        val s = (0 until 2000).map { HistorySample(t0 + it * 1000L, interior = it.toDouble(), powerW = 1000) }
        val b = bundle(s, t1 = t0 + 2_000_000, width = 300.0)
        val n = b.temp[0].data.size
        assertTrue(n in 100..150, "$n buckets")
        // the mean of a bucket lies between its first and last value
        assertTrue(b.temp[0].data.zipWithNext().all { (a, c) -> c.v!! > a.v!! })
        val few = bundle(s.take(100), t1 = t0 + 100_000, width = 300.0)
        assertEquals(100, few.temp[0].data.size, "below 1.5 points per two pixels nothing is thinned")
    }

    @Test
    fun theRangeChoicesAndTheirLabels() {
        assertEquals(listOf(30, 120, 720, 1440, 10080, 43200), RangeChoice.MINUTES)
        assertEquals(listOf("30 min", "2 h", "12 h", "24 h", "7 d", "30 d"), RangeChoice.MINUTES.map(::rangeLabel))
        assertEquals(120, RangeChoice.of(7))
        assertEquals(720, RangeChoice.of(720))
    }
}
