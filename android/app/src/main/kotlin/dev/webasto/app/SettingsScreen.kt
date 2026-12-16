package dev.webasto.app

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import webasto.protocol.randomPassphrase

data class SetupState(
    val keyStored: Boolean = false,
    val permissionsGranted: Boolean = false,
    val receiver: String? = null,
    val busy: Boolean = false,
    val message: String? = null,
    val forwardingMessage: String? = null,
)

// Edits that are not saved yet. They live above the tab switch, so changing the tab does not drop them.
class SettingsDraft(
    val passphrase: String,
    val onPassphrase: (String) -> Unit,
    val form: ForwardingForm,
    val onForm: (ForwardingForm) -> Unit,
    val sendOld: Boolean,
    val onSendOld: (Boolean) -> Unit,
)

// Einstellungen: Gerät, Zugang, Gerät einrichten, Victron, Log, Firmware, Sendeleistung, Weiterleitung, Anzeige, Daten, App.
// The runs and the typed values live in SettingsController (one per process), not in this composition.
@Composable
fun SettingsScreen(
    setup: SetupState,
    draft: SettingsDraft,
    onSaveKey: (String) -> Unit,
    onPermissions: () -> Unit,
    onAssociate: () -> Unit,
    onSaveForwarding: (ForwardingForm, Boolean) -> Unit,
    onSendNow: () -> Unit,
    theme: ThemeChoice,
    onTheme: (ThemeChoice) -> Unit,
    state: LazyListState,
) {
    val ctx = LocalContext.current
    val c = remember { SettingsController.of(ctx) }
    ObserveTab(c)
    val unit by c.unit.collectAsState()
    val addresses by c.addresses.collectAsState()
    val demo by c.demo.collectAsState()
    val session by c.session.collectAsState()
    val connState = session.observe<ConnState>(ConnState.Disconnected()) { this.state }
    val info = session.observe<webasto.protocol.Info?>(null) { this.info }
    val ready = connState is ConnState.Ready
    val receiver = info?.role == webasto.protocol.Role.RECEIVER

    ScreenList(state) {
        setup.message?.let { m -> item { WebastoCard { Text(m) } } }
        item { DeviceCard(c, setup, unit, addresses, demo, session, connState, info, onPermissions, onAssociate) }
        if (!demo) item { AccessCard(c, setup, draft, onSaveKey, connState) }
        if (!demo) item { SetupCard(c, unit, info) }
        if (!demo && ready && receiver) item { VictronCard(c) }
        if (!demo && ready && receiver) item { LogCard(c, session) }
        if (!demo && ready) item { FirmwareCard(c, info, session) }
        item { TxCard(c, session, connState) }
        item { ForwardingCard(setup, draft, onSaveForwarding, onSendNow) }
        item { DisplayCard(c, theme, onTheme) }
        item { DataCard(c, demo) }
        item { AppCard() }
    }
}

// enter() and leave() of the controller follow the tab and the activity (the shell drops the screen on a tab change).
@Composable
private fun ObserveTab(c: SettingsController) {
    val owner = LocalContext.current.findOwner()
    DisposableEffect(c, owner) {
        c.enter()
        val observer = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_START) c.enter() else if (e == Lifecycle.Event.ON_STOP) c.leave()
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose {
            owner?.lifecycle?.removeObserver(observer)
            c.leave()
        }
    }
}

private fun Context.findOwner(): LifecycleOwner? {
    var x: Context? = this
    while (x is ContextWrapper) {
        if (x is LifecycleOwner) return x
        x = x.baseContext
    }
    return null
}

private fun Context.findActivity(): Activity? {
    var x: Context? = this
    while (x is ContextWrapper) {
        if (x is Activity) return x
        x = x.baseContext
    }
    return null
}

// The state of a flow of the session; the default while there is no session.
@Composable
internal fun <T> DeviceSession?.observe(default: T, pick: DeviceSession.() -> StateFlow<T>): T {
    val flow = remember(this) { this?.pick() ?: MutableStateFlow(default) }
    return flow.collectAsState().value
}

// ---------- Gerät ----------

@Composable
private fun DeviceCard(
    c: SettingsController, s: SetupState, unit: UnitRole, a: Addresses, demo: Boolean, session: DeviceSession?,
    state: ConnState, info: webasto.protocol.Info?,
    onPermissions: () -> Unit, onAssociate: () -> Unit,
) {
    val ctx = LocalContext.current
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val got = if (r.resultCode == Activity.RESULT_OK)
            r.data?.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java) else null
        if (got != null) c.onSenderAssociated(got)
    }
    val status = session.observe<StatusSample?>(null) { this.status }
    WebastoCard {
        CardTitle(stringResource(R.string.settings_device))
        if (demo) MutedText(stringResource(R.string.settings_device_demo))
        if (!demo && a.sender.address != null) {
            Column(Modifier.selectableGroup()) {
                RadioRow(unit == UnitRole.RECEIVER, stringResource(R.string.settings_unit_receiver)) { c.select(UnitRole.RECEIVER) }
                RadioRow(unit == UnitRole.SENDER, stringResource(R.string.settings_unit_sender)) { c.select(UnitRole.SENDER) }
            }
        }
        val ref = a.of(unit)
        if (info != null) {
            val st = status?.status
            InfoRow(stringResource(R.string.settings_info_name), ref.name ?: bleName(info.role, ref.address))
            InfoRow(stringResource(R.string.settings_info_role), stringResource(if (info.role == webasto.protocol.Role.SENDER) R.string.settings_role_sender else R.string.settings_role_receiver))
            InfoRow(stringResource(R.string.settings_info_transport), when (info.transport) {
                webasto.protocol.Transport.CAN -> "CAN"
                webasto.protocol.Transport.WBUS -> "W-BUS"
                else -> stringResource(R.string.settings_transport_none)
            })
            InfoRow(stringResource(R.string.settings_info_firmware), info.fw.ifEmpty { "?" })
            InfoRow(stringResource(R.string.settings_info_profile), webasto.protocol.Proto.PROFILE_VERSION.toString())
            ref.address?.let { InfoRow(stringResource(R.string.settings_info_mac), it) }
            st?.txDbm?.let { InfoRow(stringResource(R.string.settings_info_tx), txSettingText(it, st.txAuto == true)) }
            val expected = if (unit == UnitRole.SENDER) webasto.protocol.Role.SENDER else webasto.protocol.Role.RECEIVER
            if (!demo && info.role != expected) Text(Say(Msg.WRONG_ROLE).text(), color = WebastoColors.current.err)
        } else if (ref.address != null || demo) {
            ref.address?.let { InfoRow(stringResource(R.string.settings_info_mac), it) }
        }
        InfoRow(stringResource(R.string.settings_info_connection), connectionText(state))
        if (!demo && state !is ConnState.Ready && state !is ConnState.Connecting && state !is ConnState.Authenticating && ref.address != null) {
            SecondaryButton(stringResource(R.string.settings_reconnect)) { c.reconnect() }
        }
        if (!demo && ref.address == null) MutedText(stringResource(R.string.settings_no_unit))

        Text(stringResource(if (s.permissionsGranted) R.string.settings_permissions_ok else R.string.settings_permissions_missing))
        if (!s.permissionsGranted) SecondaryButton(stringResource(R.string.settings_permissions), onClick = onPermissions)

        Text(if (s.receiver != null) stringResource(R.string.settings_associated, s.receiver) else stringResource(R.string.settings_not_associated))
        SecondaryButton(stringResource(if (s.receiver != null) R.string.settings_associate_again else R.string.settings_associate), onClick = onAssociate)
        Text(if (a.sender.address != null) stringResource(R.string.settings_sender_associated, a.sender.address) else stringResource(R.string.settings_sender_not_associated))
        SecondaryButton(stringResource(if (a.sender.address != null) R.string.settings_sender_associate_again else R.string.settings_sender_associate)) {
            val act = ctx.findActivity() ?: return@SecondaryButton
            c.associateSender(act, act.mainExecutor) { chooser.launch(IntentSenderRequest.Builder(it).build()) }
        }
        if (a.sender.address != null) SecondaryButton(stringResource(R.string.settings_sender_forget)) { c.forgetSender() }
        if (c.assocLine.say.isNotEmpty()) LineText(c.assocLine)
        MutedText(stringResource(R.string.settings_device_hint))
    }
}

// Name the unit advertises: Webasto-RX-XXXX or Webasto-TX-XXXX with the last two address bytes (lib/webasto_core/ble_name.h).
internal fun bleName(role: Int, address: String?): String {
    val tail = address?.split(':')?.takeIf { it.size == 6 }?.takeLast(2)?.joinToString("") ?: return ""
    return (if (role == webasto.protocol.Role.SENDER) "Webasto-TX-" else "Webasto-RX-") + tail.uppercase()
}

@Composable
private fun connectionText(s: ConnState): String = when (s) {
    is ConnState.Disconnected -> if (s.retryInS != null) stringResource(R.string.settings_conn_retry, s.retryInS) else stringResource(R.string.settings_conn_none)
    ConnState.Connecting -> stringResource(R.string.settings_conn_connecting)
    ConnState.Authenticating -> stringResource(R.string.settings_conn_auth)
    ConnState.Ready -> stringResource(R.string.settings_conn_ready)
    is ConnState.Failed -> when (s.reason) {
        FailReason.WRONG_PASSPHRASE -> stringResource(R.string.settings_conn_wrong_passphrase)
        FailReason.INCOMPATIBLE_FIRMWARE -> stringResource(R.string.settings_conn_incompatible)
        FailReason.TIMEOUT -> stringResource(R.string.settings_conn_timeout)
        FailReason.OTHER -> s.message
    }
}

@Composable
private fun txSettingText(dbm: Int, auto: Boolean): String =
    if (auto) stringResource(R.string.settings_tx_auto_now, dbm) else stringResource(R.string.settings_tx_dbm, dbm)

// ---------- Zugang ----------

@Composable
private fun AccessCard(c: SettingsController, s: SetupState, d: SettingsDraft, onSaveKey: (String) -> Unit, state: ConnState) {
    val keys = remember(s.busy, c.keyRev) { c.keyState() }
    WebastoCard {
        CardTitle(stringResource(R.string.settings_access))
        Text(stringResource(when {
            keys.ble && keys.lora -> R.string.settings_key_stored
            keys.ble -> R.string.settings_keys_ble_only
            else -> R.string.settings_key_not_stored
        }))
        if (state is ConnState.Failed && state.reason == FailReason.WRONG_PASSPHRASE) {
            Text(stringResource(R.string.settings_access_wrong), color = WebastoColors.current.err)
        }
        Field(stringResource(R.string.settings_passphrase_label), d.passphrase, keyboard = KeyboardType.Ascii) { c.markGenerated(false); d.onPassphrase(it) }
        PrimaryButton(stringResource(R.string.settings_passphrase_save), enabled = !s.busy) {
            onSaveKey(d.passphrase)
            // A generated passphrase stays visible: it is not stored and the other phone and the devices need it.
            if (!c.generated) d.onPassphrase("")
        }
        SecondaryButton(stringResource(R.string.settings_access_generate)) { d.onPassphrase(randomPassphrase()); c.markGenerated(true) }
        if (c.generated) Text(stringResource(R.string.settings_access_generated))
        SecondaryButton(stringResource(R.string.settings_access_forget), enabled = keys.ble || keys.lora) { d.onPassphrase(""); c.forgetKeys() }
        if (c.accessLine.say.isNotEmpty()) LineText(c.accessLine)
        MutedText(stringResource(R.string.settings_access_hint))
    }
}

// ---------- Weiterleitung (unchanged) ----------

@Composable
private fun ForwardingCard(s: SetupState, d: SettingsDraft, onSave: (ForwardingForm, Boolean) -> Unit, onSendNow: () -> Unit) {
    val f = d.form
    WebastoCard {
        CardTitle(stringResource(R.string.settings_forwarding))
        Text(stringResource(R.string.settings_nextcloud), style = MaterialTheme.typography.titleSmall)
        Field(stringResource(R.string.settings_nc_url), f.ncUrl) { d.onForm(f.copy(ncUrl = it)) }
        Field(stringResource(R.string.settings_nc_user), f.ncUser) { d.onForm(f.copy(ncUser = it)) }
        Field(stringResource(R.string.settings_nc_password), f.ncPassword, secret = true) { d.onForm(f.copy(ncPassword = it)) }
        Field(stringResource(R.string.settings_nc_table), f.ncTable, keyboard = KeyboardType.Number) { d.onForm(f.copy(ncTable = it)) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = d.sendOld, onCheckedChange = d.onSendOld, colors = CheckboxDefaults.colors(checkedColor = WebastoColors.current.accent, checkmarkColor = WebastoColors.current.accentText))
            Text(stringResource(R.string.settings_nc_send_old))
        }
        Text(stringResource(R.string.settings_mqtt), style = MaterialTheme.typography.titleSmall)
        Field(stringResource(R.string.settings_mqtt_host), f.mqttHost) { d.onForm(f.copy(mqttHost = it)) }
        Field(stringResource(R.string.settings_mqtt_port), f.mqttPort, keyboard = KeyboardType.Number) { d.onForm(f.copy(mqttPort = it)) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = f.mqttTls, onCheckedChange = { d.onForm(f.copy(mqttTls = it)) }, colors = webastoSwitchColors())
            Text(stringResource(R.string.settings_mqtt_tls))
        }
        Field(stringResource(R.string.settings_mqtt_user), f.mqttUser) { d.onForm(f.copy(mqttUser = it)) }
        Field(stringResource(R.string.settings_mqtt_password), f.mqttPassword, secret = true) { d.onForm(f.copy(mqttPassword = it)) }
        Field(stringResource(R.string.settings_mqtt_base), f.mqttBase) { d.onForm(f.copy(mqttBase = it)) }
        PrimaryButton(stringResource(R.string.settings_forwarding_save), enabled = !s.busy) { onSave(f, d.sendOld) }
        SecondaryButton(stringResource(R.string.settings_send_now), enabled = !s.busy, onClick = onSendNow)
        s.forwardingMessage?.let { Text(it) }
    }
}

// ---------- Anzeige, Daten, App ----------

@Composable
private fun DisplayCard(c: SettingsController, theme: ThemeChoice, onTheme: (ThemeChoice) -> Unit) = WebastoCard {
    CardTitle(stringResource(R.string.settings_display))
    MutedText(stringResource(R.string.settings_theme))
    Column(Modifier.selectableGroup()) {
        for (choice in ThemeChoice.entries) RadioRow(choice == theme, stringResource(themeLabel(choice))) { onTheme(choice) }
    }
    MutedText(stringResource(R.string.settings_language))
    Column(Modifier.selectableGroup()) {
        for (l in AppLanguage.entries) RadioRow(l == c.language, stringResource(languageLabel(l))) { c.chooseLanguage(l) }
    }
}

private fun themeLabel(c: ThemeChoice) = when (c) {
    ThemeChoice.System -> R.string.settings_theme_system
    ThemeChoice.Light -> R.string.settings_theme_light
    ThemeChoice.Dark -> R.string.settings_theme_dark
    ThemeChoice.Night -> R.string.settings_theme_night
}

private fun languageLabel(l: AppLanguage) = when (l) {
    AppLanguage.System -> R.string.settings_language_system
    AppLanguage.German -> R.string.settings_language_de
    AppLanguage.English -> R.string.settings_language_en
}

private fun scenarioLabel(s: DemoScenario) = when (s) {
    DemoScenario.DEFAULT -> R.string.settings_demo_default
    DemoScenario.HEAT -> R.string.settings_demo_heat
    DemoScenario.VENT -> R.string.settings_demo_vent
    DemoScenario.ERR -> R.string.settings_demo_err
    DemoScenario.NOSENSOR -> R.string.settings_demo_nosensor
    DemoScenario.STALE -> R.string.settings_demo_stale
    DemoScenario.SENDER -> R.string.settings_demo_sender
    DemoScenario.AUX -> R.string.settings_demo_aux
}

@Composable
private fun DataCard(c: SettingsController, demo: Boolean) = WebastoCard {
    CardTitle(stringResource(R.string.settings_data))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Switch(checked = demo, onCheckedChange = { c.setDemo(it) }, colors = webastoSwitchColors())
        Text(stringResource(R.string.settings_demo))
    }
    if (demo) {
        MutedText(stringResource(R.string.settings_demo_scenario))
        Column(Modifier.selectableGroup()) {
            for (s in DemoScenario.entries) RadioRow(s == c.scenario, stringResource(scenarioLabel(s))) { c.setDemo(true, s) }
        }
    }
}

private const val REPOSITORY = "https://github.com/universam1/webasto-lora-remote-ctrl"

@Composable
private fun AppCard() = WebastoCard {
    val ctx = LocalContext.current
    val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?" }
    CardTitle(stringResource(R.string.settings_app))
    InfoRow(stringResource(R.string.settings_app_version), version)
    SecondaryButton(stringResource(R.string.settings_app_repository)) {
        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(REPOSITORY)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

// ---------- shared pieces ----------

@Composable
internal fun RadioRow(selected: Boolean, label: String, onClick: () -> Unit) {
    val c = WebastoColors.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = WebastoDims.buttonHeight)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = c.accent, unselectedColor = c.muted))
        Text(label)
    }
}

@Composable
internal fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        MutedText(label)
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

// The result line under the buttons of a card.
@Composable
internal fun LineText(line: Line) {
    if (line.say.isEmpty()) return
    val c = WebastoColors.current
    Text(line.say.text(), color = when (line.tone) { Tone.OK -> c.ok; Tone.ERR -> c.err; Tone.NEUTRAL -> c.text })
}

@Composable
internal fun DangerButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    val c = WebastoColors.current
    OutlinedButton(
        onClick, Modifier.heightIn(min = WebastoDims.buttonHeight), enabled, RoundedCornerShape(WebastoDims.buttonRadius),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = c.card, contentColor = c.err, disabledContainerColor = c.card, disabledContentColor = c.err.copy(alpha = .45f)),
        border = BorderStroke(1.dp, c.err.copy(alpha = if (enabled) 1f else .45f)),
    ) { Text(text, style = MaterialTheme.typography.labelLarge) }
}

@Composable
internal fun ConfirmDialog(title: String, text: String, ok: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val c = WebastoColors.current
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = c.card, titleContentColor = c.text, textContentColor = c.text,
        title = { Text(title) }, text = { Text(text) },
        confirmButton = { GhostButton(ok, onClick = onConfirm) },
        dismissButton = { GhostButton(stringResource(R.string.settings_cancel), onClick = onDismiss) },
    )
}

@Composable
internal fun Field(
    label: String, value: String, secret: Boolean = false, keyboard: KeyboardType? = null, error: Boolean = false,
    mono: Boolean = false, caps: Boolean = false, enabled: Boolean = true, set: (String) -> Unit,
) = OutlinedTextField(
    value = value, onValueChange = set, label = { Text(label) }, singleLine = true, isError = error, enabled = enabled,
    shape = MaterialTheme.shapes.small,
    textStyle = if (mono) MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace) else MaterialTheme.typography.bodyLarge,
    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
    keyboardOptions = KeyboardOptions(
        capitalization = if (caps) KeyboardCapitalization.Characters else KeyboardCapitalization.None,
        autoCorrectEnabled = false,
        keyboardType = keyboard ?: if (secret) KeyboardType.Password else KeyboardType.Uri,
    ),
    modifier = Modifier.fillMaxWidth(),
)
