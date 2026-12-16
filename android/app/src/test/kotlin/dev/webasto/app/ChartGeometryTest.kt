package dev.webasto.app

import java.time.ZoneId
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import webasto.protocol.ChartPoint
import webasto.protocol.FuelRun

// The point to pixel mapping of the charts, checked in numbers (the drawing itself cannot run on the JVM).
class ChartGeometryTest {
    private val utc = ZoneId.of("UTC")
    private val hour = 3600000L
    private fun near(expected: Double, actual: Float, eps: Double = 0.01) = assertTrue(Math.abs(expected - actual) < eps, "expected $expected but was $actual")

    // 400 x 200 px at density 1: plot x 40..390, y 10..176
    private fun layout(spec: LineChartSpec, density: Float = 1f) = assertNotNull(layoutLines(spec, 400f * density, 200f * density, density, utc))

    private fun series(vararg p: Pair<Long, Double?>, key: String = "a", area: Boolean = false, hidden: Boolean = false) =
        ChartSeries(key, key, p.map { ChartPoint(it.first, it.second) }, area = area, hidden = hidden)

    @Test
    fun theTwoEndpointsLandOnTheCornersOfThePlot() {
        val dense = (0..60).map { it * 60000L to 10.0 + it / 6.0 }.toTypedArray()
        val l = layout(LineChartSpec(0, hour, listOf(series(*dense))))
        val p = l.plot
        assertEquals(listOf(40f, 10f, 390f, 176f), listOf(p.left, p.top, p.right, p.bottom))
        assertEquals(listOf(10.0, 20.0), listOf(p.axis.min, p.axis.max))
        near(40.0, p.x(0L)); near(390.0, p.x(hour)); near(215.0, p.x(hour / 2))
        near(176.0, p.y(10.0)); near(10.0, p.y(20.0)); near(93.0, p.y(15.0))
        val seg = l.lines.single().segments.single()
        assertEquals(61, seg.size)
        near(40.0, seg.first().x); near(176.0, seg.first().y); near(390.0, seg.last().x); near(10.0, seg.last().y)
        near(215.0, seg[30].x); near(93.0, seg[30].y)
        assertEquals(listOf(10.0, 12.0, 14.0, 16.0, 18.0, 20.0), l.yTicks.map { it.value })
        near(176.0, l.yTicks.first().y); near(10.0, l.yTicks.last().y)
    }

    @Test
    fun paddingsAndPixelsScaleWithTheDensity() {
        val l = layout(LineChartSpec(0, hour, listOf(series(0L to 10.0, hour to 20.0))), density = 2f)
        assertEquals(listOf(80f, 20f, 780f, 352f), listOf(l.plot.left, l.plot.top, l.plot.right, l.plot.bottom))
    }

    @Test
    fun theFixedAxisBoundsAreExtendedByTheData() {
        val inside = layout(LineChartSpec(0, hour, listOf(series(0L to 12.0, hour to 13.0)), yMin = 11.5, yMax = 14.5))
        assertEquals(listOf(11.0, 15.0), listOf(inside.plot.axis.min, inside.plot.axis.max))
        val over = layout(LineChartSpec(0, hour, listOf(series(0L to 3.0, hour to 6.5)), yMin = 0.0, yMax = 5.0))
        assertEquals(8.0, over.plot.axis.max, "6.5 on a step of 2")
        assertEquals(0.0, over.plot.axis.min)
    }

    @Test
    fun hiddenSeriesDoNotCountForTheAxisAndThereIsNoChartWithoutVisibleData() {
        val spec = LineChartSpec(0, hour, listOf(series(0L to 10.0, hour to 20.0, key = "a"), series(0L to 100.0, hour to 200.0, key = "b", hidden = true)))
        val l = layout(spec)
        assertEquals(1, l.lines.size)
        assertEquals(20.0, l.plot.axis.max)
        assertNull(layoutLines(LineChartSpec(0, hour, listOf(series(0L to null))), 400f, 200f, 1f, utc))
        assertNull(layoutLines(LineChartSpec(0, hour, listOf(series(2 * hour to 5.0))), 400f, 200f, 1f, utc), "outside the window")
        assertNull(layoutLines(LineChartSpec(0, hour, emptyList()), 400f, 200f, 1f, utc))
    }

    @Test
    fun nullsAndGapsBreakTheLineAndASinglePointStaysASegment() {
        val d = listOf(ChartPoint(0, 1.0), ChartPoint(60000, 2.0), ChartPoint(120000, null), ChartPoint(180000, 3.0), ChartPoint(2400000, 4.0))
        val l = layout(LineChartSpec(0, hour, listOf(ChartSeries("a", "a", d))))
        assertEquals(listOf(2, 1, 1), l.lines.single().segments.map { it.size })
    }

    @Test
    fun anAreaNeedsTwoPointsAndIsOnlyBuiltForAreaSeries() {
        val s = listOf(ChartPoint(0, 1.0), ChartPoint(60000, 2.0), ChartPoint(2400000, 3.0))
        assertEquals(listOf(2), layout(LineChartSpec(0, hour, listOf(ChartSeries("a", "a", s, area = true)))).lines.single().areas.map { it.size })
        assertTrue(layout(LineChartSpec(0, hour, listOf(ChartSeries("a", "a", s)))).lines.single().areas.isEmpty())
    }

    @Test
    fun bandsAreClampedToThePlotAndKeepAMinimumWidth() {
        val l = layout(LineChartSpec(0, hour, listOf(series(0L to 1.0, hour to 2.0)), bands = listOf(
            longArrayOf(-hour, hour / 2), longArrayOf(hour / 2, 5 * hour), longArrayOf(hour / 4, hour / 4 + 1000), longArrayOf(2 * hour, 3 * hour),
        )))
        assertEquals(3, l.bands.size, "a band outside the window is dropped")
        near(40.0, l.bands[0].x); near(175.0, l.bands[0].width)
        near(215.0, l.bands[1].x); near(175.0, l.bands[1].width)
        near(2.0, l.bands[2].width)
    }

    @Test
    fun aTouchReadsTheNearestPointOfEverySeriesInReach() {
        val a = series(0L to 10.0, 30 * 60000L to 15.0, hour to 20.0, key = "a")
        val b = series(0L to 5.0, hour to 6.0, key = "b")
        val l = layout(LineChartSpec(0, hour, listOf(a, b)))
        val p = assertNotNull(l.pick(l.plot.x(hour / 2)))
        assertEquals(30 * 60000L, p.tMs)
        near(215.0, p.x)
        assertEquals(listOf("a"), p.rows.map { it.key }, "b has no point within 2 min plus 1/200 of the window")
        assertEquals(15.0, p.rows[0].value)
        val edge = assertNotNull(l.pick(l.plot.x(100000L)))
        assertEquals(listOf("a", "b"), edge.rows.map { it.key })
        assertEquals(0L, edge.tMs)
        assertNull(layout(LineChartSpec(0, hour, listOf(series(0L to 1.0, hour to 2.0)))).pick(l.plot.x(hour / 2)))
    }

    @Test
    fun anUnknownValueInReachIsAReadingWithoutNumber() {
        val s = ChartSeries("a", "a", listOf(ChartPoint(0, 1.0), ChartPoint(30 * 60000L, null), ChartPoint(hour, 3.0)))
        val l = layout(LineChartSpec(0, hour, listOf(s)))
        val p = assertNotNull(l.pick(l.plot.x(hour / 2)))
        assertNull(p.rows.single().value)
    }

    @Test
    fun barsAreCentredOnTheirRunAndClampedIntoThePlot() {
        val runs = listOf(FuelRun(hour / 4, hour / 2, 300), FuelRun(0, 0, 150), FuelRun(hour, hour, 75))
        val l = assertNotNull(layoutBars(runs, 0, hour, 400f, 200f, 1f, utc))
        assertEquals(3, l.bars.size)
        val bw = l.bars[0].width
        near(26.0, bw)
        near(l.plot.x(hour * 3 / 8.0) - bw / 2.0, l.bars[0].x)
        near(40.0, l.bars[1].x, 0.01)
        near(390.0 - bw, l.bars[2].x)
        assertEquals(listOf(true, true, true), l.bars.map { it.label })
        assertEquals(listOf(0.0, 100.0, 200.0, 300.0), l.plot.axis.ticks)
        near(10.0, l.bars[0].top)
        near(93.0, l.bars[1].top)
        assertTrue(l.bars.all { it.radius <= 4f })
    }

    @Test
    fun barWidthShrinksWithManyRunsAndLabelsStopAfterSix() {
        val runs = (0 until 40).map { FuelRun(it * 60000L, it * 60000L + 1000, 100 + it) }
        val l = assertNotNull(layoutBars(runs, 0, hour, 400f, 200f, 1f, utc))
        near(6.0, l.bars[0].width)
        assertTrue(l.bars.none { it.label })
        assertEquals(7, assertNotNull(layoutBars(runs.take(7), 0, hour, 400f, 200f, 1f, utc)).bars.size)
        assertTrue(assertNotNull(layoutBars(runs.take(6), 0, hour, 400f, 200f, 1f, utc)).bars.all { it.label })
        near(26.0, assertNotNull(layoutBars(runs.take(1), 0, hour, 400f, 200f, 1f, utc)).bars[0].width)
    }

    @Test
    fun aBarTouchPicksTheNearestBarAndRunsOutsideTheWindowAreDropped() {
        val runs = listOf(FuelRun(0, hour / 10, 100), FuelRun(hour / 2, hour / 2, 200), FuelRun(3 * hour, 4 * hour, 50))
        val l = assertNotNull(layoutBars(runs, 0, hour, 400f, 200f, 1f, utc))
        assertEquals(2, l.bars.size)
        assertEquals(200, assertNotNull(l.pick(200f)).run.ml)
        assertEquals(100, assertNotNull(l.pick(50f)).run.ml)
        assertNull(layoutBars(listOf(FuelRun(2 * hour, 3 * hour, 10)), 0, hour, 400f, 200f, 1f, utc))
    }

    @Test
    fun timeTicksFollowThePlotWidth() {
        val narrow = layout(LineChartSpec(0, 6 * hour, listOf(series(0L to 1.0, 6 * hour to 2.0))))
        // 350 px / 62 = 5 ticks at most, 6 h / 2 h = 3 intervals: 2 h step
        assertEquals(120, narrow.stepMin)
        assertTrue(narrow.xTicks.size <= 6)
        assertEquals(narrow.xTicks.map { narrow.plot.x(it.tMs) }, narrow.xTicks.map { it.x })
    }

    @Test
    fun theChartFormatPrintsNumbersAxisLabelsAndTimes() {
        val de = ChartFormat(Locale.GERMANY, utc, hour12 = false)
        assertEquals("20,5", de.num(20.5, 1))
        assertEquals("1234", de.num(1234.2, 0))
        assertEquals("12,35", de.num(12.345, 2))
        val half = webasto.protocol.niceTicks(17.0, 21.0, 8)
        assertEquals("17,5", de.tick(17.5, half))
        val whole = webasto.protocol.niceTicks(0.0, 100.0, 4)
        assertEquals("40", de.tick(40.0, whole))
        assertEquals("12.5", ChartFormat(Locale.US, utc).num(12.5, 1))
        val t = java.time.LocalDateTime.of(2026, 1, 5, 14, 5).atZone(utc).toInstant().toEpochMilli()
        assertEquals("14:05", de.clock(t))
        assertEquals("2:05 PM", ChartFormat(Locale.US, utc, hour12 = true).clock(t))
        assertEquals("5.1.", de.day(t))
        assertEquals("5.1. 14:05", de.dateClock(t))
        assertEquals("5.1.", de.xTick(t, 1440))
        assertEquals("14:05", de.xTick(t, 360))
        assertEquals("14:05", de.title(t, 1440))
        assertEquals("5.1. 14:05", de.title(t, 10080))
    }
}
