package dev.webasto.app

import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import java.io.File
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import webasto.protocol.HISTORY_CSV_HEADER
import webasto.protocol.HistorySample
import webasto.protocol.Trip
import webasto.protocol.historyCsv

private val HISTORY_REASONS = mapOf(
    "packet too short" to R.string.history_err_short, "packet missing" to R.string.history_err_missing,
    "invalid header" to R.string.history_err_header, "format not supported" to R.string.history_err_format,
    "header missing" to R.string.history_err_no_header, "invalid packet" to R.string.history_err_packet,
    "too many records" to R.string.history_err_too_many, "invalid end" to R.string.history_err_end,
    "aborted by the receiver" to R.string.history_err_aborted, "incomplete" to R.string.history_err_incomplete,
    "unknown packet" to R.string.history_err_unknown,
)

private val TRIP_REASONS = mapOf(
    "packet too short" to R.string.trips_err_short, "packet missing" to R.string.trips_err_missing,
    "invalid packet" to R.string.trips_err_packet, "invalid end" to R.string.trips_err_end,
    "aborted by the receiver" to R.string.trips_err_aborted, "incomplete" to R.string.trips_err_incomplete,
    "unknown packet" to R.string.trips_err_unknown,
)

@Composable
private fun failText(failure: DownloadFailure, message: String?, code: Int?, reasons: Map<String, Int>, @StringRes timeout: Int): String = when (failure) {
    DownloadFailure.NOT_CONNECTED -> stringResource(R.string.history_fail_not_connected)
    DownloadFailure.BUSY -> stringResource(R.string.history_fail_busy)
    DownloadFailure.TIMEOUT -> stringResource(timeout)
    DownloadFailure.DISCONNECTED, DownloadFailure.UNSUPPORTED -> stringResource(R.string.history_fail_disconnected)
    DownloadFailure.DEVICE -> stringResource(R.string.history_fail_device, code?.toString() ?: "?")
    DownloadFailure.DATA -> reasons[message]?.let { stringResource(it) } ?: message.orEmpty()
}

// Verlauf: range chips, five charts, the trip list and the history info. The data comes from HistorySync, which records
// whichever tab is open; the screen only reads it.
@OptIn(ExperimentalFoundationApi::class, ExperimentalCoroutinesApi::class)
@Composable
fun HistoryScreen(trips: List<Trip>, fmt: TripFormat, onExport: (List<Trip>) -> Unit, state: LazyListState) {
    val ctx = LocalContext.current
    val c = WebastoColors.current
    val sync = remember { HistorySync.of(ctx) }
    val scope = rememberCoroutineScope()
    val config = LocalConfiguration.current
    val chartFmt = remember(config) { ChartFormat(Locale.getDefault(), hour12 = !DateFormat.is24HourFormat(ctx)) }
    val english = Locale.getDefault().language == "en"

    val prefs = remember { ctx.getSharedPreferences("ui", Context.MODE_PRIVATE) }
    var range by remember { mutableStateOf(RangeChoice.of(prefs.getInt("range", RangeChoice.DEFAULT))) }
    var hidden by remember { mutableStateOf(emptySet<String>()) }
    var reading by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var exportError by remember { mutableStateOf<String?>(null) }

    val version by sync.version.collectAsState()
    val download by sync.download.collectAsState()
    val tripsState by sync.trips.collectAsState()
    val connected by sync.connected.collectAsState()

    // The window ends now; it moves every 10 s unless a reading is open.
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(reading) {
        while (!reading) {
            nowMs = System.currentTimeMillis()
            delay(10_000)
        }
    }
    val widthDp = minOf(config.screenWidthDp, 720) - 32 - 28 - 2.0
    val nameList = listOf(
        stringResource(R.string.history_series_interior), stringResource(R.string.history_series_outside),
        stringResource(R.string.history_series_coolant), stringResource(R.string.history_series_target),
        stringResource(R.string.history_series_power), stringResource(R.string.history_series_starter), stringResource(R.string.history_series_board),
    )
    val names = remember(nameList) {
        mapOf(
            SeriesKey.INTERIOR to nameList[0], SeriesKey.OUTSIDE to nameList[1], SeriesKey.COOLANT to nameList[2], SeriesKey.TARGET to nameList[3],
            SeriesKey.POWER to nameList[4], SeriesKey.SOLAR to nameList[4], SeriesKey.STARTER to nameList[5], SeriesKey.BOARD to nameList[6],
        )
    }
    val t1 = nowMs
    val t0 = t1 - range * 60000L
    val bundle by produceState<ChartBundle?>(null, version, range, nowMs, widthDp, names) {
        value = withContext(Dispatchers.Default) { buildBundle(sync.samplesSince(t0), t0, t1, widthDp, names::getValue) }
    }
    val stats = remember(version, nowMs) { sync.stats() }

    val colors = mapOf(
        SeriesKey.INTERIOR to c.s1, SeriesKey.OUTSIDE to c.s3, SeriesKey.COOLANT to c.s2, SeriesKey.TARGET to c.muted,
        SeriesKey.POWER to c.s2, SeriesKey.SOLAR to c.s2, SeriesKey.STARTER to c.s1, SeriesKey.BOARD to c.s3,
    )
    val colorOf: (String) -> Color = { colors[it] ?: c.s1 }
    val nf = remember(config) { NumberFormat.getIntegerInstance(Locale.getDefault()) }
    val onReading: (Boolean) -> Unit = { reading = it }
    val emptyText = stringResource(R.string.history_empty)
    // The specs stay the same objects until data or the shown series change, so the layouts and the gestures keep running.
    val b = bundle
    val tempSpec = remember(b, hidden) { b?.let { LineChartSpec(it.t0, it.t1, it.temp.map { s -> s.copy(hidden = s.key in hidden) }) } }
    val powerSpec = remember(b) { b?.let { LineChartSpec(it.t0, it.t1, it.power, it.bands, yMin = 0.0, yMax = 5.0) } }
    val batterySpec = remember(b, hidden) {
        b?.let { LineChartSpec(it.t0, it.t1, it.battery.map { s -> s.copy(hidden = s.key in hidden) }, yMin = 11.5, yMax = 14.5) }
    }
    val solarSpec = remember(b) { b?.let { LineChartSpec(it.t0, it.t1, it.solar, yMin = 0.0, yMax = 100.0) } }
    fun toggle(key: String) { hidden = if (key in hidden) hidden - key else hidden + key }

    // The trips of the watched receiver from the logbook (the visit fills it too); the parameter is the receiver of the newest visit.
    val db = remember { AppDb.get(ctx).log() }
    val own by remember {
        sync.key.flatMapLatest { k -> if (k == null || k == HistorySync.DEMO_KEY) flowOf(null) else db.tripsOf(k).map { l -> l.map { it.toTrip() } } }
    }.collectAsState(null)
    val shownTrips = tripsState.trips ?: own ?: trips
    val receiver by sync.receiver.collectAsState()
    val failedTripsText = tripsState.failed?.let { failText(it.failure, it.message, it.code, TRIP_REASONS, R.string.trips_fail_timeout) }
    val tripNote = when {
        shownTrips.isNotEmpty() -> null
        tripsState.kind == TripsKind.UNSUPPORTED -> stringResource(R.string.history_trips_old_firmware)
        tripsState.kind == TripsKind.FAILED -> stringResource(R.string.history_trips_failed, failedTripsText.orEmpty())
        tripsState.kind == TripsKind.OK -> stringResource(R.string.history_no_trips)
        else -> stringResource(R.string.history_trips_loading)
    }
    val tripHead = if (shownTrips.isEmpty()) null else
        fmt.summary(shownTrips) + if (!connected && tripsState.atMs > 0) " · " + stringResource(R.string.history_trips_as_of, fmt.visitTime(tripsState.atMs)) else ""
    val downloadText = when (val d = download) {
        is DownloadState.Loading ->
            if (d.total > 0) stringResource(R.string.history_loading_progress, nf.format(d.records), nf.format(d.total)) else stringResource(R.string.history_loading)
        is DownloadState.Failed -> stringResource(R.string.history_load_failed, failText(d.failure, d.message, d.code, HISTORY_REASONS, R.string.history_fail_timeout))
        else -> null
    }
    val info = historyInfo(stats, chartFmt, nf)

    ScreenList(state) {
        stickyHeader {
            Row(
                Modifier.fillMaxWidth().background(c.bg).horizontalScroll(rememberScrollState()).padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (m in RangeChoice.MINUTES) Chip(rangeLabel(m), m == range) { range = m; prefs.edit().putInt("range", m).apply() }
            }
        }
        if (downloadText != null) item {
            WebastoCard(spacing = 2.dp) {
                Text(downloadText, color = if (download is DownloadState.Failed) c.err else c.muted, style = MaterialTheme.typography.bodyMedium)
            }
        }
        item {
            ChartCard(stringResource(R.string.history_chart_temp), "°C", null) {
                Legend(b?.temp.orEmpty(), hidden, colorOf, ::toggle)
                if (tempSpec != null) LineChart(
                    tempSpec, 210.dp, stringResource(R.string.history_desc_temp), emptyText, chartFmt, range, colorOf,
                    { chartFmt.num(it, 1) + " °C" }, { v, a -> chartFmt.tick(v, a) }, onReading,
                ) else Box(Modifier.height(210.dp))
            }
        }
        item {
            ChartCard(stringResource(R.string.history_chart_power), "kW", null, key = {
                Box(Modifier.size(10.dp).background(c.band, RoundedCornerShape(3.dp)).border(1.dp, c.s2, RoundedCornerShape(3.dp)))
                Text(stringResource(R.string.history_band_key), color = c.muted, style = MaterialTheme.typography.bodySmall)
            }) {
                if (powerSpec != null) LineChart(
                    powerSpec, 170.dp, stringResource(R.string.history_desc_power), emptyText,
                    chartFmt, range, colorOf, { chartFmt.num(it, 2) + " kW" }, { v, a -> chartFmt.tick(v, a) }, onReading,
                ) else Box(Modifier.height(170.dp))
            }
        }
        item {
            ChartCard(stringResource(R.string.history_chart_battery), "V", null) {
                Legend(b?.battery.orEmpty(), hidden, colorOf, ::toggle)
                if (batterySpec != null) LineChart(
                    batterySpec, 190.dp, stringResource(R.string.history_desc_battery), emptyText,
                    chartFmt, range, colorOf, { chartFmt.num(it, 2) + " V" }, { v, _ -> chartFmt.num(v, 1) }, onReading,
                ) else Box(Modifier.height(190.dp))
            }
        }
        item {
            ChartCard(stringResource(R.string.history_chart_solar), "W", b?.yieldWh?.let { stringResource(R.string.history_yield_today, nf.format(it)) }) {
                if (solarSpec != null) LineChart(
                    solarSpec, 170.dp, stringResource(R.string.history_desc_solar), emptyText,
                    chartFmt, range, colorOf, { chartFmt.num(it, 0) + " W" }, { v, a -> chartFmt.tick(v, a) }, onReading,
                ) else Box(Modifier.height(170.dp))
            }
        }
        item {
            ChartCard(stringResource(R.string.history_chart_fuel), "ml", b?.let { stringResource(R.string.history_fuel_total, nf.format(it.fuel.totalMl)) }) {
                if (b != null) BarChart(
                    b.fuel.runs, b.t0, b.t1, 160.dp, stringResource(R.string.history_desc_fuel), emptyText, stringResource(R.string.history_series_run),
                    chartFmt, c.s2, { nf.format(Math.round(it)) + " ml" }, onReading,
                ) else Box(Modifier.height(160.dp))
            }
        }
        // Like the PWA: with a receiver connected, or while there is a list.
        if (receiver || shownTrips.isNotEmpty()) item {
            WebastoCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        CardTitle(stringResource(R.string.history_trips))
                        tripHead?.let { MutedText(it) }
                    }
                    if (shownTrips.isNotEmpty()) SecondaryButton(stringResource(R.string.history_trips_csv)) { onExport(shownTrips) }
                }
                tripNote?.let { MutedText(it) }
            }
        }
        items(shownTrips, key = { "${it.id}/${it.startMs}" }) { TripRow(it, fmt) }
        item {
            WebastoCard {
                MutedText(info)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryButton(stringResource(R.string.history_export_csv), Modifier.weight(1f), enabled = stats.size > 0) {
                        scope.launch {
                            exportError = withContext(Dispatchers.Default) { shareHistoryCsv(ctx, sync.allSamples(), english) }
                        }
                    }
                    DangerButton(stringResource(R.string.history_clear), Modifier.weight(1f)) { confirmClear = true }
                }
                exportError?.let { Text(stringResource(R.string.history_export_failed, it), color = c.err, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }

    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        containerColor = c.card,
        title = { Text(stringResource(R.string.history_clear_title)) },
        text = { Text(stringResource(R.string.history_clear_text)) },
        confirmButton = {
            TextButton({ confirmClear = false; scope.launch { sync.clear() } }) { Text(stringResource(R.string.history_clear_confirm), color = c.err) }
        },
        dismissButton = { TextButton({ confirmClear = false }) { Text(stringResource(R.string.history_cancel), color = c.accent) } },
    )
}

internal fun rangeLabel(min: Int) = when {
    min < 120 -> "$min min"
    min <= 1440 -> "${min / 60} h"
    else -> "${min / 1440} d"
}

@Composable
private fun historyInfo(s: HistoryStats, f: ChartFormat, nf: NumberFormat): String {
    val first = s.firstMs ?: return stringResource(R.string.history_info_none)
    return stringResource(R.string.history_info, nf.format(s.size), f.clock(first)) +
        if (s.remote > 0) stringResource(R.string.history_info_remote, nf.format(s.remote)) else ""
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    val c = WebastoColors.current
    val shape = RoundedCornerShape(22.dp)
    Box(
        Modifier.heightIn(min = 44.dp).clip(shape).background(if (selected) c.accent else c.card, shape)
            .border(1.dp, if (selected) c.accent else c.border, shape)
            .selectable(selected, role = Role.RadioButton, onClick = onClick).padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = if (selected) c.accentText else c.text, fontWeight = FontWeight.Medium) }
}

// Head with title, unit and a note on the right; the legend or key goes into the content.
@Composable
private fun ChartCard(title: String, unit: String, note: String?, key: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    val c = WebastoColors.current
    WebastoCard(spacing = 4.dp) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
            Text(
                buildAnnotatedString {
                    append(title)
                    withStyle(SpanStyle(color = c.muted, fontSize = 13.6.sp, fontWeight = FontWeight.Normal)) { append("  $unit") }
                },
                style = MaterialTheme.typography.titleMedium,
            )
            if (key != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) { key() }
            else note?.let { Text(it, color = c.muted, style = MaterialTheme.typography.bodySmall) }
        }
        if (key != null && note != null) Text(note, color = c.muted, style = MaterialTheme.typography.bodySmall)
        content()
    }
}

// Toggle buttons that show or hide a series of the chart below.
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Legend(series: List<ChartSeries>, hidden: Set<String>, colorOf: (String) -> Color, onToggle: (String) -> Unit) {
    val c = WebastoColors.current
    FlowRow(Modifier.fillMaxWidth()) {
        for (s in series) {
            val off = s.key in hidden
            Row(
                Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp))
                    .toggleable(!off, role = Role.Checkbox) { onToggle(s.key) }.padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (s.dash) Box(Modifier.width(14.dp).height(2.dp).background(c.muted.copy(alpha = if (off) .5f else 1f)))
                else Box(Modifier.size(10.dp).background(colorOf(s.key).copy(alpha = if (off) .5f else 1f), RoundedCornerShape(50)))
                Text(
                    s.name, color = if (off) c.text.copy(alpha = .5f) else c.text, fontWeight = FontWeight.Medium, fontSize = 13.6.sp,
                    textDecoration = if (off) TextDecoration.LineThrough else null,
                )
            }
        }
    }
}

@Composable
private fun DangerButton(text: String, modifier: Modifier, onClick: () -> Unit) {
    val c = WebastoColors.current
    OutlinedButton(
        onClick, modifier.heightIn(min = WebastoDims.buttonHeight), shape = RoundedCornerShape(WebastoDims.buttonRadius),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = c.card, contentColor = c.err),
        border = BorderStroke(1.dp, c.err),
    ) { Text(text, style = MaterialTheme.typography.labelLarge) }
}

@Composable
private fun TripRow(t: Trip, fmt: TripFormat) = WebastoCard(spacing = 2.dp) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(fmt.title(t), Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
        Text(fmt.distance(t), fontWeight = FontWeight.SemiBold)
    }
    Text(fmt.detail(t), color = WebastoColors.current.muted, style = MaterialTheme.typography.bodySmall)
}

private val PHASE_DE = listOf("Unbekannt", "Aus", "Heizt", "Nachlauf", "Lüftet", "Fehler")
private val PHASE_EN = listOf("Unknown", "Off", "Heating", "Run-on", "Ventilating", "Error")
private val CSV_HEADER_EN = listOf(
    "Time", "Phase", "Phase_Text", "Power_W", "Fuel_ml", "Coolant_C", "Inside_C", "Outside_C", "Starter_Battery_V", "Climate_Status",
    "Target_C", "Gap", "Board_Battery_V", "Solar_PV_W", "Solar_Yield_Wh",
)

// Writes the history as CSV (BOM, German Excel style, English in an English app) and opens the share sheet.
// Returns the error text, null on success.
private fun shareHistoryCsv(ctx: Context, samples: List<HistorySample>, english: Boolean): String? = try {
    val dir = File(ctx.cacheDir, "export").apply { mkdirs() }
    val file = File(dir, "standheizung-verlauf.csv")
    val text = historyCsv(
        samples, decimal = if (english) '.' else ',', phaseText = if (english) PHASE_EN else PHASE_DE,
        header = if (english) CSV_HEADER_EN else HISTORY_CSV_HEADER,
    )
    file.writeText("\uFEFF" + text, Charsets.UTF_8)
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).setType("text/csv").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    ctx.startActivity(Intent.createChooser(send, file.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    null
} catch (e: Exception) {
    e.message ?: e.javaClass.simpleName
}
