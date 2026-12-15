package dev.webasto.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import webasto.protocol.Trip

data class SetupState(
    val keyStored: Boolean = false,
    val permissionsGranted: Boolean = false,
    val receiver: String? = null,
    val busy: Boolean = false,
    val message: String? = null,
)

@Composable
fun AppScreen(
    setup: SetupState,
    visit: VisitEntity?,
    trips: List<Trip>,
    onSaveKey: (String) -> Unit,
    onPermissions: () -> Unit,
    onAssociate: () -> Unit,
    onExport: (List<Trip>) -> Unit,
) {
    val ctx = LocalContext.current
    val dark = isSystemInDarkTheme()
    val scheme = if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    val fmt = remember { TripFormat() }
    MaterialTheme(colorScheme = scheme) {
        Surface(Modifier.fillMaxSize()) {
            LazyColumn(
                Modifier.statusBarsPadding(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { SetupCard(setup, visit, fmt, onSaveKey, onPermissions, onAssociate) }
                item { StatusCard(visit, fmt) }
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text(Texts.TRIPS, style = MaterialTheme.typography.titleMedium)
                            Text(if (trips.isEmpty()) Texts.NO_TRIPS else fmt.summary(trips))
                        }
                        if (trips.isNotEmpty()) Button(onClick = { onExport(trips) }) { Text(Texts.EXPORT_CSV) }
                    }
                }
                items(trips, key = { "${it.id}/${it.startMs}" }) { TripRow(it, fmt) }
            }
        }
    }
}

@Composable
private fun SetupCard(
    s: SetupState,
    visit: VisitEntity?,
    fmt: TripFormat,
    onSaveKey: (String) -> Unit,
    onPermissions: () -> Unit,
    onAssociate: () -> Unit,
) {
    var passphrase by remember { mutableStateOf("") }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(Texts.SETUP, style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = passphrase,
                onValueChange = { passphrase = it },
                label = { Text(Texts.PASSPHRASE_LABEL) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(enabled = !s.busy, onClick = { onSaveKey(passphrase); passphrase = "" }) { Text(Texts.PASSPHRASE_SAVE) }
            Text(if (s.keyStored) Texts.KEY_STORED else Texts.KEY_NOT_STORED)

            Text(if (s.permissionsGranted) Texts.PERMISSIONS_OK else Texts.PERMISSIONS_MISSING)
            if (!s.permissionsGranted) Button(onClick = onPermissions) { Text(Texts.PERMISSIONS) }

            Text(if (s.receiver != null) "${Texts.ASSOCIATED}: ${s.receiver}" else Texts.NOT_ASSOCIATED)
            Button(onClick = onAssociate) { Text(if (s.receiver != null) Texts.ASSOCIATE_AGAIN else Texts.ASSOCIATE) }

            Text("${Texts.LAST_VISIT}: " + (visit?.let { fmt.visitTime(it.timeMs) } ?: Texts.NO_VISIT))
            s.message?.let { Text(it) }
        }
    }
}

@Composable
private fun StatusCard(visit: VisitEntity?, fmt: TripFormat) {
    if (visit == null) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(Texts.STATUS, style = MaterialTheme.typography.titleMedium)
            Text("${Texts.LAST_VISIT}: ${fmt.visitTime(visit.timeMs)}")
            Text("${Texts.ODOMETER}: " + (visit.odometerKm?.let { "${fmt.number(it)} km" } ?: "?"))
            visit.ignitionOn?.let { Text("${Texts.IGNITION}: ${if (it) Texts.ON else Texts.OFF}") }
            Text(visit.message, color = if (visit.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun TripRow(t: Trip, fmt: TripFormat) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(fmt.title(t), style = MaterialTheme.typography.bodyLarge)
            Text(fmt.distance(t), style = MaterialTheme.typography.bodyLarge)
        }
        Text(fmt.detail(t), style = MaterialTheme.typography.bodySmall)
    }
}
