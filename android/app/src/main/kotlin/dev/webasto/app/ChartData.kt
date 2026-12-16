package dev.webasto.app

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import webasto.protocol.Axis
import webasto.protocol.ChartPoint
import webasto.protocol.FuelRuns
import webasto.protocol.HistorySample
import webasto.protocol.bucketize
import webasto.protocol.fuelRuns
import webasto.protocol.heatingBands

// The series of the five charts from the samples of a time window (pwa/app.js renderCharts).

object RangeChoice {
    // Minutes; the PWA chips 30 min, 2 h, 12 h, 24 h, 7 d, 30 d.
    val MINUTES = listOf(30, 120, 720, 1440, 10080, 43200)
    const val DEFAULT = 120
    fun of(min: Int): Int = if (min in MINUTES) min else DEFAULT
}

class ChartBundle(
    val t0: Long,
    val t1: Long,
    val temp: List<ChartSeries>,
    val power: List<ChartSeries>,
    val bands: List<LongArray>,
    val battery: List<ChartSeries>,
    val solar: List<ChartSeries>,
    val yieldWh: Int?,
    val fuel: FuelRuns,
)

object SeriesKey {
    const val INTERIOR = "interior"
    const val OUTSIDE = "outside"
    const val COOLANT = "coolant"
    const val TARGET = "targetC"
    const val POWER = "powerW"
    const val STARTER = "starterV"
    const val BOARD = "boardV"
    const val SOLAR = "solarPvW"
}

private fun pts(samples: List<HistorySample>, divisor: Double = 1.0, v: (HistorySample) -> Double?): List<ChartPoint> =
    samples.map { s -> ChartPoint(s.tMs, v(s)?.let { it / divisor }, s.gap, s.periodMs) }

// Display decimation: more points than 1.5 per two pixels are averaged into one bucket per two pixels.
fun thin(data: List<ChartPoint>, t0: Long, t1: Long, widthDp: Double): List<ChartPoint> =
    if (data.size > widthDp * 1.5) bucketize(data, t0, t1, Math.round(widthDp).toInt()) else data

// widthDp: width of the chart; names: display name per series key.
fun buildBundle(samples: List<HistorySample>, t0: Long, t1: Long, widthDp: Double, names: (String) -> String): ChartBundle {
    val w = maxOf(240.0, widthDp) / 2
    fun series(key: String, dash: Boolean = false, area: Boolean = false, divisor: Double = 1.0, v: (HistorySample) -> Double?) =
        ChartSeries(key, names(key), thin(pts(samples, divisor, v), t0, t1, w), dash, area)
    var yield: Int? = null
    for (i in samples.indices.reversed()) if (samples[i].yieldWh != null) { yield = samples[i].yieldWh; break }
    return ChartBundle(
        t0, t1,
        temp = listOf(
            series(SeriesKey.INTERIOR) { it.interior }, series(SeriesKey.OUTSIDE) { it.outside },
            series(SeriesKey.COOLANT) { it.coolant }, series(SeriesKey.TARGET, dash = true) { it.targetC?.toDouble() },
        ),
        power = listOf(series(SeriesKey.POWER, area = true, divisor = 1000.0) { it.powerW?.toDouble() }),
        bands = heatingBands(samples),
        battery = listOf(series(SeriesKey.STARTER) { it.starterV }, series(SeriesKey.BOARD) { it.boardV }),
        solar = listOf(series(SeriesKey.SOLAR, area = true) { it.pvW?.toDouble() }),
        yieldWh = yield,
        fuel = fuelRuns(samples),
    )
}

// Number and time text of the charts. hour12 gives "2:05 PM" like the PWA setting.
class ChartFormat(
    val locale: Locale = Locale.getDefault(),
    val zone: ZoneId = ZoneId.systemDefault(),
    val hour12: Boolean = false,
) {
    private val symbols = DecimalFormatSymbols(locale)
    private val clockFmt = DateTimeFormatter.ofPattern(if (hour12) "h:mm a" else "HH:mm", Locale.ENGLISH).withZone(zone)
    private val dayFmt = DateTimeFormatter.ofPattern("d.M.", locale).withZone(zone)

    fun num(v: Double, digits: Int): String = DecimalFormat(if (digits > 0) "0." + "0".repeat(digits) else "0", symbols).format(v)

    // Axis label with as many decimals as the step needs.
    fun tick(v: Double, axis: Axis, fixed: Int? = null): String =
        num(v, fixed ?: maxOf(0, -Math.floor(Math.log10(axis.step)).toInt()))

    fun clock(t: Long): String = clockFmt.format(Instant.ofEpochMilli(t))
    fun day(t: Long): String = dayFmt.format(Instant.ofEpochMilli(t))
    fun dateClock(t: Long): String = day(t) + " " + clock(t)

    // The x axis shows days from a step of one day, the time of day below.
    fun xTick(t: Long, stepMin: Int): String = if (stepMin >= 1440) day(t) else clock(t)

    // The title of a reading: the clock for a window of up to 24 h, with the date beyond.
    fun title(t: Long, rangeMin: Int): String = if (rangeMin > 1440) dateClock(t) else clock(t)
}
