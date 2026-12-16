package webasto.protocol

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

// Axis ticks and picking helpers of the charts (pwa/charts.js niceStep, niceTicks, timeTicks, extent, nearestIndex).

class Axis(val min: Double, val max: Double, val step: Double, val ticks: List<Double>)

fun niceStep(range: Double, count: Int): Double {
    val raw = range / maxOf(1, count)
    val mag = Math.pow(10.0, Math.floor(Math.log10(raw)))
    val n = raw / mag
    return (if (n < 1.5) 1 else if (n < 3) 2 else if (n < 7) 5 else 10) * mag
}

// Rounds to the decimals the step needs, so 0.1 + 0.2 shows as 0.3.
private fun roundTo(v: Double, step: Double): Double {
    val d = maxOf(0, -Math.floor(Math.log10(step)).toInt() + 1)
    return BigDecimal(v).setScale(minOf(d, 8), RoundingMode.HALF_UP).toDouble()
}

// Axis with round tick values that covers [min, max].
fun niceTicks(min: Double, max: Double, count: Int = 4): Axis {
    var lo0 = min
    var hi0 = max
    if (!lo0.isFinite() || !hi0.isFinite()) { lo0 = 0.0; hi0 = 1.0 }
    if (lo0 == hi0) {
        val pad = if (Math.abs(lo0) > 1) Math.abs(lo0) * 0.1 else 1.0
        lo0 -= pad; hi0 += pad
    }
    val step = niceStep(hi0 - lo0, count)
    val lo = Math.floor(lo0 / step + 1e-9) * step
    val hi = Math.ceil(hi0 / step - 1e-9) * step
    val ticks = ArrayList<Double>()
    var v = lo
    while (v <= hi + step * 1e-6 && ticks.size < 1000) { ticks.add(roundTo(v, step)); v += step }
    return Axis(roundTo(lo, step), roundTo(hi, step), step, ticks)
}

class TimeTicks(val ticks: List<Long>, val stepMin: Int)

// Minutes; the day steps keep a 30 day window readable (the PWA stops at 12 h).
val TIME_STEPS_MIN = listOf(1, 2, 5, 10, 15, 30, 60, 120, 180, 360, 720, 1440, 2880, 10080)

private fun localToInstant(localMs: Long, zone: ZoneId): Long =
    LocalDateTime.ofEpochSecond(Math.floorDiv(localMs, 1000L), 0, ZoneOffset.UTC).atZone(zone).toInstant().toEpochMilli()

// Tick times on round local clock values (5 min, 15 min, 1 h, 6 h, 1 d ...), at most maxCount inside [t0, t1] unless
// even the largest step gives more. Each tick is placed in local time, so a change of the UTC offset inside the window
// moves no tick off the clock grid.
fun timeTicks(t0: Long, t1: Long, maxCount: Int = 5, zone: ZoneId = ZoneId.systemDefault()): TimeTicks {
    val span = (t1 - t0) / 60000.0
    val stepMin = TIME_STEPS_MIN.firstOrNull { span / it <= maxCount } ?: TIME_STEPS_MIN.last()
    val step = stepMin * 60000L
    val offset = zone.rules.getOffset(java.time.Instant.ofEpochMilli(t0)).totalSeconds * 1000L
    var local = -Math.floorDiv(-(t0 + offset), step) * step
    val out = ArrayList<Long>()
    while (out.size < 1000) {
        val t = localToInstant(local, zone)
        if (t > t1) break
        if (t >= t0) out.add(t)
        local += step
    }
    return TimeTicks(out, stepMin)
}

class Extent(val min: Double, val max: Double)

// Smallest and largest known value among the points in [t0, t1]; null if there are none.
fun extent(series: List<List<ChartPoint>>, t0: Long, t1: Long): Extent? {
    var lo = Double.POSITIVE_INFINITY
    var hi = Double.NEGATIVE_INFINITY
    for (data in series) for (p in data) {
        val v = p.v ?: continue
        if (p.tMs in t0..t1) { if (v < lo) lo = v; if (v > hi) hi = v }
    }
    return if (lo == Double.POSITIVE_INFINITY) null else Extent(lo, hi)
}

// Index of the point closest to time t (data sorted by time), or -1.
fun nearestIndex(data: List<ChartPoint>, t: Double): Int {
    if (data.isEmpty()) return -1
    var lo = 0
    var hi = data.size - 1
    while (lo < hi) { val mid = (lo + hi) ushr 1; if (data[mid].tMs < t) lo = mid + 1 else hi = mid }
    if (lo > 0 && Math.abs(data[lo - 1].tMs - t) <= Math.abs(data[lo].tMs - t)) lo--
    return lo
}
