package dev.webasto.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import webasto.protocol.Axis

// Charts on a Compose Canvas. The numbers come from ChartGeometry (tested); this file only walks them and draws.

class TipRow(val color: Color, val name: String, val text: String)
class TipData(val x: Float, val title: String, val rows: List<TipRow>)

private const val TIP_HIDE_MS = 3000L

// Frame of one chart: measures itself, draws the axes, hands the plot to the caller's draw, shows the crosshair and
// the tooltip while a finger is down or moves horizontally. A vertical swipe still scrolls the list.
@Composable
private fun ChartBox(
    height: Dp,
    description: String,
    emptyText: String,
    onSize: (IntSize) -> Unit,
    plot: PlotArea?,
    pick: (Float) -> TipData?,
    onReading: (Boolean) -> Unit,
    draw: DrawScope.(cursor: TipData?) -> Unit,
) {
    val c = WebastoColors.current
    var width by remember { mutableFloatStateOf(0f) }
    val plotNow by rememberUpdatedState(plot)
    var cursor by remember { mutableStateOf<Float?>(null) }
    var touching by remember { mutableStateOf(false) }
    var lifts by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current.density
    LaunchedEffect(touching, lifts) {
        onReading(touching || cursor != null)
        if (!touching && lifts > 0) { delay(TIP_HIDE_MS); cursor = null; onReading(false) }
    }
    val tip = cursor?.let(pick)
    Box(
        Modifier.fillMaxWidth().height(height).onSizeChanged { width = it.width.toFloat(); onSize(it) }
            .semantics { contentDescription = description },
    ) {
        if (plot == null) {
            if (width > 0f) Text(emptyText, Modifier.align(Alignment.Center).padding(horizontal = 16.dp), color = c.muted, textAlign = TextAlign.Center)
            return@Box
        }
        Canvas(
            Modifier.fillMaxWidth().height(height).pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val p = down.position
                    val plot = plotNow ?: return@awaitEachGesture
                    if (p.x < plot.left || p.x > plot.right || p.y < plot.top || p.y > plot.bottom) return@awaitEachGesture
                    touching = true
                    cursor = p.x
                    val slop = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                    if (slop != null) horizontalDrag(down.id) { change -> change.consume(); cursor = change.position.x }
                    touching = false
                    lifts++
                }
            },
        ) { draw(tip) }
        if (tip != null) {
            val onLeft = tip.x < width / 2
            Tip(
                tip,
                Modifier.align(if (onLeft) Alignment.TopStart else Alignment.TopEnd).padding(
                    top = 4.dp,
                    start = if (onLeft) ((tip.x + 12 * density) / density).dp else 0.dp,
                    end = if (onLeft) 0.dp else ((width - tip.x + 12 * density) / density).dp,
                ),
            )
        }
    }
}

@Composable
private fun Tip(tip: TipData, modifier: Modifier) {
    val c = WebastoColors.current
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier.background(c.card, shape).border(1.dp, c.border, shape).padding(horizontal = 9.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(tip.title, color = c.muted, fontSize = 11.5.sp)
        for (r in tip.rows) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(10.dp).background(r.color, RoundedCornerShape(3.dp)))
                Text(r.name + " ", color = c.text, fontSize = 12.8.sp, maxLines = 1)
                Text(r.text, color = c.text, fontSize = 12.8.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
    }
}

private fun tickStyle(c: WebastoColors) = TextStyle(color = c.muted, fontSize = 11.sp)

// Grid, tick labels and the baseline (pwa/charts.js axes).
private fun DrawScope.drawAxes(
    plot: PlotArea, yTicks: List<YTick>, xTicks: List<XTick>, stepMin: Int, c: WebastoColors, tm: TextMeasurer,
    fmt: ChartFormat, yLabel: (Double) -> String,
) {
    val d = density
    val style = tickStyle(c)
    for (t in yTicks) {
        drawLine(c.grid, Offset(plot.left, t.y), Offset(plot.right, t.y), strokeWidth = d)
        val r = tm.measure(yLabel(t.value), style)
        drawText(r, topLeft = Offset(plot.left - 6 * d - r.size.width, t.y - r.size.height / 2f))
    }
    for (t in xTicks) {
        drawLine(c.border, Offset(t.x, plot.bottom), Offset(t.x, plot.bottom + 4 * d), strokeWidth = d)
        val r = tm.measure(fmt.xTick(t.tMs, stepMin), style)
        drawText(r, topLeft = Offset(t.x - r.size.width / 2f, plot.bottom + 6 * d))
    }
    drawLine(c.border, Offset(plot.left, plot.bottom), Offset(plot.right, plot.bottom), strokeWidth = d)
}

private fun DrawScope.drawCrosshair(tip: TipData?, plot: PlotArea, c: WebastoColors) {
    if (tip == null) return
    drawLine(
        c.muted, Offset(tip.x, plot.top), Offset(tip.x, plot.bottom), strokeWidth = density,
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(3 * density, 3 * density)),
    )
}

private fun List<PxPoint>.toPath(): Path = Path().also { p ->
    p.moveTo(first().x, first().y)
    for (i in 1 until size) p.lineTo(this[i].x, this[i].y)
}

private fun DrawScope.drawLines(layout: LineLayout, c: WebastoColors, colorOf: (String) -> Color) {
    val d = density
    val plot = layout.plot
    for (b in layout.bands) drawRect(c.band, Offset(b.x, plot.top), Size(b.width, plot.bottom - plot.top))
    clipRect(plot.left, plot.top - 2 * d, plot.right, plot.bottom + 2 * d) {
        for (g in layout.lines) {
            val color = if (g.series.dash) c.muted else colorOf(g.series.key)
            for (a in g.areas) {
                val p = Path()
                p.moveTo(a.first().x, plot.bottom)
                for (pt in a) p.lineTo(pt.x, pt.y)
                p.lineTo(a.last().x, plot.bottom)
                p.close()
                drawPath(p, colorOf(g.series.key).copy(alpha = .18f), style = Fill)
            }
            val stroke = Stroke(
                width = 2 * d, cap = StrokeCap.Round, join = StrokeJoin.Round,
                pathEffect = if (g.series.dash) PathEffect.dashPathEffect(floatArrayOf(5 * d, 4 * d)) else null,
            )
            for (seg in g.segments) {
                if (seg.size == 1) drawCircle(color, radius = d, center = Offset(seg[0].x, seg[0].y))
                else drawPath(seg.toPath(), color, style = stroke)
            }
        }
    }
}

// valueText formats one reading of a series; unknown values show "?".
@Composable
fun LineChart(
    spec: LineChartSpec,
    height: Dp,
    description: String,
    emptyText: String,
    fmt: ChartFormat,
    rangeMin: Int,
    colorOf: (String) -> Color,
    valueText: (Double) -> String,
    yLabel: (Double, Axis) -> String,
    onReading: (Boolean) -> Unit,
) {
    val c = WebastoColors.current
    val density = LocalDensity.current.density
    val tm = rememberTextMeasurer()
    var size by remember { mutableStateOf(IntSize.Zero) }
    val layout = remember(spec, size, density, fmt) {
        if (size.width > 0) layoutLines(spec, size.width.toFloat(), size.height.toFloat(), density, fmt.zone) else null
    }
    ChartBox(
        height, description, emptyText, { size = it }, layout?.plot,
        pick = { px ->
            layout?.pick(px)?.let { p ->
                TipData(p.x, fmt.title(p.tMs, rangeMin), p.rows.map { TipRow(if (it.key == SeriesKey.TARGET) c.muted else colorOf(it.key), it.name, it.value?.let(valueText) ?: UNKNOWN_VALUE) })
            }
        },
        onReading = onReading,
    ) { tip ->
        if (layout == null) return@ChartBox
        drawLines(layout, c, colorOf)
        drawAxes(layout.plot, layout.yTicks, layout.xTicks, layout.stepMin, c, tm, fmt) { yLabel(it, layout.plot.axis) }
        drawCrosshair(tip, layout.plot, c)
    }
}

// Bars of the heating runs; label shows the value above a bar when there are at most six.
@Composable
fun BarChart(
    runs: List<webasto.protocol.FuelRun>,
    t0: Long,
    t1: Long,
    height: Dp,
    description: String,
    emptyText: String,
    runName: String,
    fmt: ChartFormat,
    color: Color,
    valueText: (Double) -> String,
    onReading: (Boolean) -> Unit,
) {
    val c = WebastoColors.current
    val density = LocalDensity.current.density
    val tm = rememberTextMeasurer()
    var size by remember { mutableStateOf(IntSize.Zero) }
    val layout = remember(runs, t0, t1, size, density, fmt) {
        if (size.width > 0) layoutBars(runs, t0, t1, size.width.toFloat(), size.height.toFloat(), density, fmt.zone) else null
    }
    ChartBox(
        height, description, emptyText, { size = it }, layout?.plot,
        pick = { px -> layout?.pick(px)?.let { b -> TipData(b.centerX, fmt.title(b.run.t0Ms, 0), listOf(TipRow(color, runName, valueText(b.run.ml.toDouble())))) } },
        onReading = onReading,
    ) { tip ->
        if (layout == null) return@ChartBox
        val d = density
        drawAxes(layout.plot, layout.yTicks, layout.xTicks, layout.stepMin, c, tm, fmt) { fmt.tick(it, layout.plot.axis) }
        for (b in layout.bars) {
            val bottom = layout.plot.bottom
            val p = Path()
            p.moveTo(b.x, bottom)
            p.lineTo(b.x, b.top + b.radius)
            p.quadraticTo(b.x, b.top, b.x + b.radius, b.top)
            p.lineTo(b.x + b.width - b.radius, b.top)
            p.quadraticTo(b.x + b.width, b.top, b.x + b.width, b.top + b.radius)
            p.lineTo(b.x + b.width, bottom)
            p.close()
            drawPath(p, color)
            if (b.label) {
                val r = tm.measure(valueText(b.run.ml.toDouble()), tickStyle(c))
                drawText(r, topLeft = Offset(b.centerX - r.size.width / 2f, b.top - 4 * d - r.size.height))
            }
        }
        drawCrosshair(tip, layout.plot, c)
    }
}

const val UNKNOWN_VALUE = "?"
