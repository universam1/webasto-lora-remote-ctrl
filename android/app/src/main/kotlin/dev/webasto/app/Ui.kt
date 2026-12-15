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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.Alignment
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import webasto.protocol.Trip

data class SetupState(
    val keyStored: Boolean = false,
    val permissionsGranted: Boolean = false,
    val receiver: String? = null,
    val busy: Boolean = false,
    val message: String? = null,
    val forwardingMessage: String? = null,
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
    forwarding: ForwardingForm,
    onSaveForwarding: (ForwardingForm, Boolean) -> Unit,
    onSendNow: () -> Unit,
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
                item { ForwardingCard(setup, forwarding, onSaveForwarding, onSendNow) }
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

@Composable
private fun ForwardingCard(s: SetupState, initial: ForwardingForm, onSave: (ForwardingForm, Boolean) -> Unit, onSendNow: () -> Unit) {
    var f by remember(initial) { mutableStateOf(initial) }
    var sendOld by remember { mutableStateOf(false) }
    @Composable
    fun field(label: String, value: String, secret: Boolean = false, number: Boolean = false, set: (String) -> Unit) = OutlinedTextField(
        value = value, onValueChange = set, label = { Text(label) }, singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (number) KeyboardType.Number else if (secret) KeyboardType.Password else KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth(),
    )
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(Texts.FORWARDING, style = MaterialTheme.typography.titleMedium)
            Text(Texts.NEXTCLOUD, style = MaterialTheme.typography.titleSmall)
            field(Texts.NC_URL, f.ncUrl) { v -> f = ForwardingForm(v, f.ncUser, f.ncPassword, f.ncTable, f.mqttHost, f.mqttPort, f.mqttTls, f.mqttUser, f.mqttPassword, f.mqttBase) }
            field(Texts.NC_USER, f.ncUser) { v -> f = ForwardingForm(f.ncUrl, v, f.ncPassword, f.ncTable, f.mqttHost, f.mqttPort, f.mqttTls, f.mqttUser, f.mqttPassword, f.mqttBase) }
            field(Texts.NC_PASSWORD, f.ncPassword, secret = true) { v -> f = ForwardingForm(f.ncUrl, f.ncUser, v, f.ncTable, f.mqttHost, f.mqttPort, f.mqttTls, f.mqttUser, f.mqttPassword, f.mqttBase) }
            field(Texts.NC_TABLE, f.ncTable, number = true) { v -> f = ForwardingForm(f.ncUrl, f.ncUser, f.ncPassword, v, f.mqttHost, f.mqttPort, f.mqttTls, f.mqttUser, f.mqttPassword, f.mqttBase) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = sendOld, onCheckedChange = { sendOld = it })
                Text(Texts.NC_SEND_OLD)
            }
            Text(Texts.MQTT, style = MaterialTheme.typography.titleSmall)
            field(Texts.MQTT_HOST, f.mqttHost) { v -> f = ForwardingForm(f.ncUrl, f.ncUser, f.ncPassword, f.ncTable, v, f.mqttPort, f.mqttTls, f.mqttUser, f.mqttPassword, f.mqttBase) }
            field(Texts.MQTT_PORT, f.mqttPort, number = true) { v -> f = ForwardingForm(f.ncUrl, f.ncUser, f.ncPassword, f.ncTable, f.mqttHost, v, f.mqttTls, f.mqttUser, f.mqttPassword, f.mqttBase) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Switch(checked = f.mqttTls, onCheckedChange = { v -> f = ForwardingForm(f.ncUrl, f.ncUser, f.ncPassword, f.ncTable, f.mqttHost, f.mqttPort, v, f.mqttUser, f.mqttPassword, f.mqttBase) })
                Text(Texts.MQTT_TLS)
            }
            field(Texts.MQTT_USER, f.mqttUser) { v -> f = ForwardingForm(f.ncUrl, f.ncUser, f.ncPassword, f.ncTable, f.mqttHost, f.mqttPort, f.mqttTls, v, f.mqttPassword, f.mqttBase) }
            field(Texts.MQTT_PASSWORD, f.mqttPassword, secret = true) { v -> f = ForwardingForm(f.ncUrl, f.ncUser, f.ncPassword, f.ncTable, f.mqttHost, f.mqttPort, f.mqttTls, f.mqttUser, v, f.mqttBase) }
            field(Texts.MQTT_BASE, f.mqttBase) { v -> f = ForwardingForm(f.ncUrl, f.ncUser, f.ncPassword, f.ncTable, f.mqttHost, f.mqttPort, f.mqttTls, f.mqttUser, f.mqttPassword, v) }
            Button(enabled = !s.busy, onClick = { onSave(f, sendOld) }) { Text(Texts.FORWARDING_SAVE) }
            Button(enabled = !s.busy, onClick = onSendNow) { Text(Texts.SEND_NOW) }
            s.forwardingMessage?.let { Text(it) }
        }
    }
}
