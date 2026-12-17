package dev.webasto.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import webasto.protocol.Trip

private val TRIP_REASONS = mapOf(
    "packet too short" to R.string.trips_err_short, "packet missing" to R.string.trips_err_missing,
    "invalid packet" to R.string.trips_err_packet, "invalid end" to R.string.trips_err_end,
    "aborted by the receiver" to R.string.trips_err_aborted, "incomplete" to R.string.trips_err_incomplete,
    "unknown packet" to R.string.trips_err_unknown,
)

// Fahrten: the trips of the receiver, newest first, grouped by day. The data comes from HistorySync and the logbook.
@OptIn(ExperimentalCoroutinesApi::class)
@Composable
fun TripsScreen(trips: List<Trip>, fmt: TripFormat, onExport: (List<Trip>) -> Unit, state: LazyListState) {
    val ctx = LocalContext.current
    val sync = remember { HistorySync.of(ctx) }
    val tripsState by sync.trips.collectAsState()
    val connected by sync.connected.collectAsState()
    val receiver by sync.receiver.collectAsState()

    // The trips of the watched receiver from the logbook (the visit fills it too); the parameter is the receiver of the newest visit.
    val db = remember { AppDb.get(ctx).log() }
    val own by remember {
        sync.key.flatMapLatest { k -> if (k == null || k == HistorySync.DEMO_KEY) flowOf(null) else db.tripsOf(k).map { l -> l.map { it.toTrip() } } }
    }.collectAsState(null)
    val shown = tripsState.trips ?: own ?: trips
    val sorted = remember(shown) { shown.sortedWith(compareByDescending<Trip> { it.dated }.thenByDescending { it.startMs ?: 0L }) }
    val days = remember(sorted, fmt) { sorted.groupBy { fmt.dayKey(it) }.toList() }

    val failedText = tripsState.failed?.let { failText(it.failure, it.message, it.code, TRIP_REASONS, R.string.trips_fail_timeout) }
    val note = when {
        shown.isNotEmpty() -> null
        tripsState.kind == TripsKind.UNSUPPORTED -> stringResource(R.string.history_trips_old_firmware)
        tripsState.kind == TripsKind.FAILED -> stringResource(R.string.history_trips_failed, failedText.orEmpty())
        tripsState.kind == TripsKind.OK -> stringResource(R.string.history_no_trips)
        else -> stringResource(R.string.history_trips_loading)
    }
    val head = if (shown.isEmpty()) null else
        fmt.summary(shown) + if (!connected && tripsState.atMs > 0) " · " + stringResource(R.string.history_trips_as_of, fmt.visitTime(tripsState.atMs)) else ""

    ScreenList(state) {
        if (receiver || shown.isNotEmpty()) item {
            WebastoCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        CardTitle(stringResource(R.string.history_trips))
                        head?.let { MutedText(it) }
                    }
                    if (shown.isNotEmpty()) SecondaryButton(stringResource(R.string.history_trips_csv)) { onExport(shown) }
                }
                note?.let { MutedText(it) }
            }
        }
        for ((day, list) in days) {
            item(key = "day/$day") { DayHeader(fmt.heading(list.first()), fmt.summary(list)) }
            items(list.size, key = { "${list[it].id}/${list[it].startMs}" }) { TripCard(list[it], fmt) }
        }
    }
}

@Composable
private fun DayHeader(title: String, summary: String) {
    Column(Modifier.padding(start = 4.dp, top = 8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(summary, color = WebastoColors.current.muted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun TripCard(t: Trip, fmt: TripFormat) = WebastoCard(spacing = 2.dp) {
    val muted = WebastoColors.current.muted
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(fmt.times(t), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(fmt.distance(t), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
    val duration = fmt.duration(t)
    if (duration != null) Text(duration, color = muted, style = MaterialTheme.typography.bodyMedium)
    Text(fmt.detail(t), color = muted, style = MaterialTheme.typography.bodySmall)
}
