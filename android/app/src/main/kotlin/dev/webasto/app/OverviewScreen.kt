package dev.webasto.app

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

// Übersicht: the status of the last visit. The live values of the PWA follow in a later step.
@Composable
fun OverviewScreen(visit: VisitEntity?, fmt: TripFormat, state: LazyListState) = ScreenList(state) {
    item { StatusCard(visit, fmt) }
}

@Composable
private fun StatusCard(visit: VisitEntity?, fmt: TripFormat) = WebastoCard(spacing = 4.dp) {
    CardTitle(stringResource(R.string.overview_status))
    if (visit == null) {
        Text(stringResource(R.string.overview_last_visit, stringResource(R.string.overview_no_visit)))
        return@WebastoCard
    }
    Text(stringResource(R.string.overview_last_visit, fmt.visitTime(visit.timeMs)))
    Text(visit.odometerKm?.let { stringResource(R.string.overview_odometer, fmt.number(it)) } ?: stringResource(R.string.overview_odometer_unknown))
    visit.ignitionOn?.let {
        Text(stringResource(R.string.overview_ignition, stringResource(if (it) R.string.overview_on else R.string.overview_off)))
    }
    Text(visit.message, color = if (visit.ok) MaterialTheme.colorScheme.onSurface else WebastoColors.current.err)
}
