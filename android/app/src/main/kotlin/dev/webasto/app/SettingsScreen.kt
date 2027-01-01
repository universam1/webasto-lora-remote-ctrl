package dev.webasto.app

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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

// Einstellungen: a grouped list (Verbindung, Am Gerät, Daten, App) and one detail page per row, see SettingsNav.
// The runs and the typed values live in SettingsController (one per process), not in this composition. Only the open
// page is composed, so the forms with credentials exist only on their page.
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
    LaunchedEffect(demo) { c.nav.demoChanged(demo) }
    val back = { c.nav.back(); Unit }

    // A page that the demo does not have is not composed for the one frame before demoChanged closes it.
    val page = c.nav.page.takeIf { !demo || it.inDemo() } ?: SettingsPage.Home
    when (page) {
        SettingsPage.Home -> SettingsHome(c, setup, draft, unit, addresses, demo, session, connState, info, theme, state)
        SettingsPage.Units -> UnitsPage(c, setup, unit, addresses, demo, session, connState, info, onPermissions, onAssociate, back)
        SettingsPage.Light -> LightPage(c, session, connState, back)
        SettingsPage.Access -> AccessPage(c, setup, draft, onSaveKey, connState, back)
        SettingsPage.Setup -> SetupPage(c, unit, info, back)
        SettingsPage.Tx -> TxPage(c, session, connState, back)
        SettingsPage.Victron -> VictronPage(c, back)
        SettingsPage.Log -> LogPage(c, session, back)
        SettingsPage.Firmware -> FirmwarePage(c, info, session, back)
        SettingsPage.Forwarding -> ForwardingPage(setup, draft, onSaveForwarding, onSendNow, back)
        SettingsPage.HomeNet -> HomeNetPage(back)
        SettingsPage.Display -> DisplayPage(c, theme, onTheme, back)
        SettingsPage.About -> AboutPage(c, back)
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

internal fun Context.findActivity(): Activity? {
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

// ---------- the list ----------

@Composable
private fun SettingsHome(
    c: SettingsController, setup: SetupState, draft: SettingsDraft, unit: UnitRole, a: Addresses, demo: Boolean,
    session: DeviceSession?, connState: ConnState, info: webasto.protocol.Info?, theme: ThemeChoice, state: LazyListState,
) {
    val pages = availablePages(
        demo, connState is ConnState.Ready, info?.role == webasto.protocol.Role.RECEIVER, a.light.address != null, unit == UnitRole.LIGHT,
    )
    val open = c.nav::open
    val col = WebastoColors.current
    ScreenList(state) {
        setup.message?.let { m -> item { WebastoCard { Text(m) } } }
        item {
            val ref = a.of(unit)
            val keys = remember(setup.busy, c.keyRev) { c.keyState() }
            SettingsGroup(stringResource(R.string.settings_group_connection)) {
                row {
                    val wrong = connState is ConnState.Failed && connState.reason == FailReason.WRONG_PASSPHRASE
                    val missing = !setup.permissionsGranted && !demo
                    SettingsRow(
                        WebastoIcons.Link, stringResource(R.string.settings_device),
                        when {
                            missing -> stringResource(R.string.settings_permissions_missing)
                            demo -> stringResource(R.string.settings_device_demo_short)
                            ref.address == null -> stringResource(R.string.settings_not_associated_short)
                            else -> (ref.name ?: info?.let { bleName(it.role, ref.address) } ?: ref.address) + " · " + connectionText(connState)
                        },
                        if (missing || wrong) col.err else androidx.compose.ui.graphics.Color.Unspecified,
                    ) { open(SettingsPage.Units) }
                }
                if (SettingsPage.Light in pages) row {
                    SettingsRow(WebastoIcons.Sun, stringResource(R.string.light_title), stringResource(R.string.light_summary)) {
                        c.openLight()
                        open(SettingsPage.Light)
                    }
                }
                if (SettingsPage.Access in pages) row {
                    SettingsRow(
                        WebastoIcons.Key, stringResource(R.string.settings_access),
                        stringResource(when {
                            keys.ble && keys.lora -> R.string.settings_access_sum_ok
                            keys.ble -> R.string.settings_access_sum_ble
                            else -> R.string.settings_access_sum_none
                        }),
                        if (!keys.ble) col.err else androidx.compose.ui.graphics.Color.Unspecified,
                    ) { open(SettingsPage.Access) }
                }
            }
        }
        item {
            val status = session.observe<StatusSample?>(null) { this.status }
            SettingsGroup(stringResource(R.string.settings_group_device)) {
                if (!demo && (a.sender.address != null || a.light.address != null)) row {
                    SettingsControlRow {
                        Text(stringResource(R.string.settings_unit_target), color = col.muted, style = MaterialTheme.typography.bodyMedium)
                        UnitChoice(c, unit, a)
                    }
                }
                if (SettingsPage.Tx in pages) row {
                    val st = status?.status
                    val dbm = st?.txDbm
                    SettingsRow(
                        WebastoIcons.Radio, stringResource(R.string.settings_tx_title),
                        when {
                            dbm != null -> txSettingText(dbm, st?.txAuto == true)
                            connState is ConnState.Ready -> stringResource(R.string.settings_tx_no_display)
                            else -> connectionText(connState)
                        },
                    ) { open(SettingsPage.Tx) }
                }
                if (SettingsPage.Setup in pages) row {
                    SettingsRow(WebastoIcons.Sliders, stringResource(R.string.settings_setup), stringResource(R.string.settings_setup_sum)) { open(SettingsPage.Setup) }
                }
                if (SettingsPage.Victron in pages) row {
                    SettingsRow(WebastoIcons.Sun, stringResource(R.string.settings_victron), stringResource(R.string.settings_victron_sum)) { open(SettingsPage.Victron) }
                }
                if (SettingsPage.Log in pages) row {
                    SettingsRow(
                        WebastoIcons.Terminal, stringResource(R.string.settings_log),
                        stringResource(if (c.logOn) R.string.settings_log_sum_on else R.string.settings_log_sum_off),
                    ) { open(SettingsPage.Log) }
                }
                if (SettingsPage.Firmware in pages) row {
                    SettingsRow(
                        WebastoIcons.Download, stringResource(R.string.settings_firmware),
                        info?.let { stringResource(R.string.settings_firmware_info, roleName(it.role), it.fw.ifEmpty { "?" }) },
                    ) { open(SettingsPage.Firmware) }
                }
            }
        }
        item {
            val fwd = forwardingSummary(draft.form)
            SettingsGroup(stringResource(R.string.settings_data)) {
                row {
                    SettingsRow(
                        WebastoIcons.Upload, stringResource(R.string.settings_forwarding),
                        if (fwd.none) stringResource(R.string.settings_fwd_sum_none) else listOfNotNull(
                            fwd.nextcloud?.let { stringResource(R.string.settings_fwd_sum_nc, it) },
                            fwd.mqtt?.let { stringResource(R.string.settings_fwd_sum_mqtt, it) },
                        ).joinToString(" · "),
                    ) { open(SettingsPage.Forwarding) }
                }
                row {
                    val ctx = LocalContext.current
                    val ssid = remember { HomeNet.configured(ctx) }
                    val granted = remember { HomeNet.permitted(ctx) }
                    SettingsRow(
                        WebastoIcons.Home, stringResource(R.string.home_title), homeSummary(ssid, granted),
                        if (ssid.isNotEmpty() && !granted) col.err else androidx.compose.ui.graphics.Color.Unspecified,
                    ) { open(SettingsPage.HomeNet) }
                }
                row { SettingsSwitchRow(WebastoIcons.Flask, stringResource(R.string.settings_demo), stringResource(R.string.settings_demo_sum), demo) { c.setDemo(it) } }
                if (demo) row { ScenarioRow(c) }
            }
        }
        item {
            SettingsGroup(stringResource(R.string.settings_app)) {
                row {
                    SettingsRow(WebastoIcons.Contrast, stringResource(R.string.settings_display), displaySummary(theme, c.language)) { open(SettingsPage.Display) }
                }
                row { SettingsRow(WebastoIcons.Info, stringResource(R.string.settings_about), appVersion()) { open(SettingsPage.About) } }
            }
        }
    }
}


internal fun roleNameRes(role: Int) = when (role) {
    webasto.protocol.Role.SENDER -> R.string.settings_role_sender
    webasto.protocol.Role.LIGHT -> R.string.settings_role_light
    else -> R.string.settings_role_receiver
}

@Composable
private fun roleName(role: Int) = stringResource(roleNameRes(role))

@Composable
internal fun appVersion(): String {
    val ctx = LocalContext.current
    return remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?" }
}

// The choice of the unit that the device pages act on.
@Composable
internal fun UnitChoice(c: SettingsController, unit: UnitRole, a: Addresses) = SegmentedChoice(
    listOfNotNull(
        UnitRole.RECEIVER to stringResource(R.string.settings_role_receiver),
        (UnitRole.SENDER to stringResource(R.string.settings_role_sender)).takeIf { a.sender.address != null },
        (UnitRole.LIGHT to stringResource(R.string.settings_role_light)).takeIf { a.light.address != null },
    ),
    unit,
) { c.select(it) }

@Composable
private fun displaySummary(theme: ThemeChoice, language: AppLanguage) =
    stringResource(R.string.settings_display_sum, stringResource(themeLabel(theme)), stringResource(languageLabel(language)))

// The demo scenario: the summary shows the current one, the dialog lists the eight.
@Composable
private fun ScenarioRow(c: SettingsController) {
    var open by remember { mutableStateOf(false) }
    SettingsRow(WebastoIcons.List, stringResource(R.string.settings_demo_scenario), stringResource(scenarioLabel(c.scenario))) { open = true }
    if (open) PickerDialog(
        stringResource(R.string.settings_demo_scenario), DemoScenario.entries.map { it to stringResource(scenarioLabel(it)) }, c.scenario,
        { c.setDemo(true, it) }, { open = false },
    )
}

internal fun themeLabel(c: ThemeChoice) = when (c) {
    ThemeChoice.System -> R.string.settings_theme_system
    ThemeChoice.Light -> R.string.settings_theme_light
    ThemeChoice.Dark -> R.string.settings_theme_dark
    ThemeChoice.Night -> R.string.settings_theme_night
}

internal fun languageLabel(l: AppLanguage) = when (l) {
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

// Name the unit advertises: Webasto-RX-XXXX, Webasto-TX-XXXX or Webasto-LT-XXXX with the last two address bytes (lib/webasto_core/ble_name.h).
internal fun bleName(role: Int, address: String?): String {
    val tail = address?.split(':')?.takeIf { it.size == 6 }?.takeLast(2)?.joinToString("") ?: return ""
    val prefix = when (role) {
        webasto.protocol.Role.SENDER -> "Webasto-TX-"
        webasto.protocol.Role.LIGHT -> "Webasto-LT-"
        else -> "Webasto-RX-"
    }
    return prefix + tail.uppercase()
}

@Composable
internal fun connectionText(s: ConnState): String = when (s) {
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
internal fun txSettingText(dbm: Int, auto: Boolean): String =
    if (auto) stringResource(R.string.settings_tx_auto_now, dbm) else stringResource(R.string.settings_tx_dbm, dbm)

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
internal fun DangerButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val c = WebastoColors.current
    OutlinedButton(
        onClick, Modifier.heightIn(min = WebastoDims.buttonHeight).then(modifier), enabled, RoundedCornerShape(WebastoDims.buttonRadius),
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
