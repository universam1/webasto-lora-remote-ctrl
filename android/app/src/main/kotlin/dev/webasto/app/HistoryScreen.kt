package dev.webasto.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import webasto.protocol.Trip

// Verlauf: trips of the newest receiver, newest first, with the CSV export.
@Composable
fun HistoryScreen(trips: List<Trip>, fmt: TripFormat, onExport: (List<Trip>) -> Unit, state: LazyListState) = ScreenList(state) {
    item {
        WebastoCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    CardTitle(stringResource(R.string.history_trips))
                    MutedText(if (trips.isEmpty()) stringResource(R.string.history_no_trips) else fmt.summary(trips))
                }
                if (trips.isNotEmpty()) SecondaryButton(stringResource(R.string.history_export_csv)) { onExport(trips) }
            }
        }
    }
    items(trips, key = { "${it.id}/${it.startMs}" }) { TripRow(it, fmt) }
}

@Composable
private fun TripRow(t: Trip, fmt: TripFormat) = WebastoCard(spacing = 2.dp) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(fmt.title(t), Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
        Text(fmt.distance(t), fontWeight = FontWeight.SemiBold)
    }
    Text(fmt.detail(t), color = WebastoColors.current.muted, style = MaterialTheme.typography.bodySmall)
}
