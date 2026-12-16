package dev.webasto.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import webasto.protocol.ChartPoint
import webasto.protocol.HistorySample
import webasto.protocol.chartSegments

// Points of one series for the small curves (pts() of pwa/app.js): the value, the gap flag and the period of the sample.
fun sparkPoints(samples: List<HistorySample>, value: (HistorySample) -> Double?): List<ChartPoint> =
    samples.map { ChartPoint(it.tMs, value(it), it.gap, it.periodMs) }

// Value range of the curve in the window; null when it has fewer than two points there. A flat curve gets a range of 1.
fun sparkRange(points: List<ChartPoint>, t0: Long, t1: Long): Pair<Double, Double>? {
    val pts = points.filter { it.tMs >= t0 && it.v != null }
    if (pts.size < 2) return null
    val vs = pts.filter { it.tMs <= t1 }.mapNotNull { it.v }
    if (vs.isEmpty()) return null
    val lo = vs.min()
    val hi = vs.max().let { if (it == lo) lo + 1 else it }
    return lo to hi
}

// The line of the last 30 minutes with a dot at its end. now is read while drawing, so the curve moves without a recomposition.
@Composable
fun OverviewSpark(points: List<ChartPoint>, now: State<Long>, windowMs: Long, color: Color, height: Dp, modifier: Modifier = Modifier) {
    Canvas(modifier.fillMaxWidth().height(height)) {
        val t1 = now.value
        val t0 = t1 - windowMs
        val (lo, hi) = sparkRange(points, t0, t1) ?: return@Canvas
        val d = density
        val inset = 2f * d
        fun px(t: Long) = inset + ((t - t0).toDouble() / (t1 - t0)).toFloat() * (size.width - 2 * inset)
        fun py(v: Double) = size.height - 3f * d - ((v - lo) / (hi - lo)).toFloat() * (size.height - 6f * d)
        val visible = points.filter { it.tMs >= t0 }
        var last: Offset? = null
        for (seg in chartSegments(visible)) {
            val path = Path()
            seg.forEachIndexed { i, p ->
                val o = Offset(px(p.tMs), py(p.v!!))
                if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
                last = o
            }
            drawPath(path, color, style = Stroke(2f * d, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        last?.let { drawCircle(color, 2.5f * d, it) }
    }
}
