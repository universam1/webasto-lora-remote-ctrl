package dev.webasto.app

import java.time.ZoneId
import webasto.protocol.Axis
import webasto.protocol.ChartPoint
import webasto.protocol.FuelRun
import webasto.protocol.GAP_MS
import webasto.protocol.chartSegments
import webasto.protocol.extent
import webasto.protocol.nearestIndex
import webasto.protocol.niceTicks
import webasto.protocol.timeTicks

// Chart layout without Compose types: data in, pixels out (pwa/charts.js line, bars, makePlot, interact). All sizes in
// px; the paddings are dp values times the density. The drawing code only walks the result.

class PxPoint(val x: Float, val y: Float)

data class ChartSeries(
    val key: String,
    val name: String,
    val data: List<ChartPoint>,
    val dash: Boolean = false,
    val area: Boolean = false,
    val hidden: Boolean = false,
)

class LineChartSpec(
    val t0: Long,
    val t1: Long,
    val series: List<ChartSeries>,
    val bands: List<LongArray> = emptyList(),
    // The axis covers at least yMin..yMax (extended by the data).
    val yMin: Double? = null,
    val yMax: Double? = null,
    val gapMs: Long = GAP_MS,
)

// The plot rectangle with the maps from time and value to pixel.
class PlotArea(val left: Float, val top: Float, val right: Float, val bottom: Float, val t0: Long, val t1: Long, val axis: Axis) {
    fun x(t: Double): Float = (left + (t - t0) / (t1 - t0) * (right - left)).toFloat()
    fun x(t: Long): Float = x(t.toDouble())
    fun y(v: Double): Float = (bottom - (v - axis.min) / (axis.max - axis.min) * (bottom - top)).toFloat()
    fun timeAt(px: Float): Double = t0 + (px - left).toDouble() / (right - left) * (t1 - t0)
}

object ChartPads {
    const val LEFT = 40f
    const val RIGHT = 10f
    const val TOP = 10f
    const val BOTTOM = 24f
    const val TICK_SPACING = 62f
}

fun makePlot(widthPx: Float, heightPx: Float, density: Float, t0: Long, t1: Long, axis: Axis) =
    PlotArea(ChartPads.LEFT * density, ChartPads.TOP * density, widthPx - ChartPads.RIGHT * density, heightPx - ChartPads.BOTTOM * density, t0, t1, axis)

class YTick(val value: Double, val y: Float)
class XTick(val tMs: Long, val x: Float)
class BandRect(val x: Float, val width: Float)
class LineGeo(val series: ChartSeries, val segments: List<List<PxPoint>>, val areas: List<List<PxPoint>>)

class PickRow(val key: String, val name: String, val value: Double?)
class Pick(val x: Float, val tMs: Long, val rows: List<PickRow>)

private fun yTicks(plot: PlotArea) = plot.axis.ticks.map { YTick(it, plot.y(it)) }

// Time ticks, at most one per 62 dp of plot width (5 if the plot is narrower than one).
private fun xTicks(plot: PlotArea, density: Float, zone: ZoneId): Pair<List<XTick>, Int> {
    val n = Math.floor(((plot.right - plot.left) / density / ChartPads.TICK_SPACING).toDouble()).toInt().let { if (it == 0) 5 else it }
    val t = timeTicks(plot.t0, plot.t1, n, zone)
    return t.ticks.map { XTick(it, plot.x(it)) } to t.stepMin
}

class LineLayout(
    val plot: PlotArea,
    val yTicks: List<YTick>,
    val xTicks: List<XTick>,
    val stepMin: Int,
    val bands: List<BandRect>,
    val lines: List<LineGeo>,
) {
    // The values under a touch at px, as in interact() of the PWA: a series counts when its nearest point is within
    // 2 min plus 1/200 of the window. Null when no series has one.
    fun pick(px: Float): Pick? {
        val t = plot.timeAt(px)
        val rows = ArrayList<PickRow>()
        var best: Long? = null
        for (g in lines) {
            val data = g.series.data
            val i = nearestIndex(data, t)
            if (i < 0 || Math.abs(data[i].tMs - t) > PICK_BASE_MS + (plot.t1 - plot.t0) / 200.0) continue
            val p = data[i]
            if (best == null || Math.abs(p.tMs - t) < Math.abs(best - t)) best = p.tMs
            rows.add(PickRow(g.series.key, g.series.name, p.v))
        }
        val b = best ?: return null
        return Pick(plot.x(b), b, rows)
    }

    companion object { const val PICK_BASE_MS = 120000L }
}

// Null when no visible series has a known value in the window (the chart then shows its empty text).
fun layoutLines(spec: LineChartSpec, widthPx: Float, heightPx: Float, density: Float, zone: ZoneId = ZoneId.systemDefault()): LineLayout? {
    val vis = spec.series.filter { !it.hidden }
    val ext = extent(vis.map { it.data }, spec.t0, spec.t1) ?: return null
    val lo = spec.yMin?.let { minOf(it, ext.min) } ?: ext.min
    val hi = spec.yMax?.let { maxOf(it, ext.max) } ?: ext.max
    val axis = niceTicks(lo, hi, 4)
    val plot = makePlot(widthPx, heightPx, density, spec.t0, spec.t1, axis)
    val bands = ArrayList<BandRect>()
    for (b in spec.bands) {
        val x0 = maxOf(plot.left, plot.x(b[0]))
        val x1 = minOf(plot.right, plot.x(b[1]))
        if (x1 > x0 || (b[1] >= spec.t0 && b[0] <= spec.t1)) bands.add(BandRect(x0, maxOf(2f, x1 - x0)))
    }
    val (ticks, step) = xTicks(plot, density, zone)
    val lines = vis.map { s ->
        val segs = chartSegments(s.data, spec.gapMs).map { seg -> seg.map { PxPoint(plot.x(it.tMs), plot.y(it.v!!)) } }
        val areas = if (s.area) segs.filter { it.size > 1 } else emptyList()
        LineGeo(s, segs, areas)
    }
    return LineLayout(plot, yTicks(plot), ticks, step, bands, lines)
}

class BarGeo(val x: Float, val width: Float, val top: Float, val radius: Float, val run: FuelRun, val label: Boolean) {
    val centerX: Float get() = x + width / 2
}

class BarLayout(val plot: PlotArea, val yTicks: List<YTick>, val xTicks: List<XTick>, val stepMin: Int, val bars: List<BarGeo>) {
    // The bar nearest to px, null without bars.
    fun pick(px: Float): BarGeo? = bars.minByOrNull { Math.abs(it.centerX - px) }
}

// Bars for heating runs; null when no run touches the window.
fun layoutBars(runs: List<FuelRun>, t0: Long, t1: Long, widthPx: Float, heightPx: Float, density: Float, zone: ZoneId = ZoneId.systemDefault()): BarLayout? {
    val vis = runs.filter { it.t1Ms >= t0 && it.t0Ms <= t1 }
    if (vis.isEmpty()) return null
    val axis = niceTicks(0.0, vis.maxOf { it.ml }.toDouble(), 3)
    val plot = makePlot(widthPx, heightPx, density, t0, t1, axis)
    val bw = maxOf(6f * density, minOf(26f * density, (plot.right - plot.left) / maxOf(8.0, vis.size * 2.2).toFloat()))
    val bars = vis.map { r ->
        val mid = plot.x((r.t0Ms + r.t1Ms) / 2.0)
        val x = maxOf(plot.left, minOf(plot.right - bw, mid - bw / 2))
        val y = plot.y(r.ml.toDouble())
        val rr = minOf(4f * density, bw / 2, plot.bottom - y)
        BarGeo(x, bw, y, rr, r, vis.size <= 6)
    }
    val (ticks, step) = xTicks(plot, density, zone)
    return BarLayout(plot, yTicks(plot), ticks, step, bars)
}
