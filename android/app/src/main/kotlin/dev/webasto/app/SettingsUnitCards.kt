package dev.webasto.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.roundToInt
import webasto.protocol.Commands
import webasto.protocol.FwVersion
import webasto.protocol.Info
import webasto.protocol.Role
import webasto.protocol.filterLines
import webasto.protocol.txControlState

// Detail pages that act on the selected unit: Gerät einrichten, Victron, Log, Firmware, Sendeleistung.

private enum class Ask { CLEAR, NET }

private val full = Modifier.fillMaxWidth()

@Composable
internal fun SetupPage(c: SettingsController, unit: UnitRole, info: Info?, onBack: () -> Unit) {
    val keys = remember(c.keyRev) { c.keyState() }
    val f = c.fields
    var ask by remember { mutableStateOf<Ask?>(null) }
    val sender = unit == UnitRole.SENDER || info?.role == Role.SENDER
    val off = c.setupBusy || c.victronBusy || c.fwBusy
    SettingsDetail(stringResource(R.string.settings_setup), onBack) {
        WebastoCard {
            Text(stringResource(R.string.settings_setup_target, stringResource(if (sender) R.string.settings_role_sender else R.string.settings_role_receiver)), style = MaterialTheme.typography.titleSmall)
            MutedText(stringResource(R.string.settings_setup_intro))
            Text(stringResource(when {
                keys.ble && keys.lora -> R.string.settings_setup_keys_both
                keys.ble -> R.string.settings_setup_keys_ble
                else -> R.string.settings_setup_keys_none
            }))
        }
        WebastoCard {
            CardTitle(stringResource(R.string.settings_wifi_1))
            NetField(c, "ssid0", R.string.settings_ssid, f.wifi[0].ssid) { c.fields = f.withWifi(0, f.wifi[0].copy(ssid = it)) }
            NetField(c, "user0", R.string.settings_user, f.wifi[0].user) { c.fields = f.withWifi(0, f.wifi[0].copy(user = it)) }
            NetField(c, "anon0", R.string.settings_anonymous, f.wifi[0].anonymousId) { c.fields = f.withWifi(0, f.wifi[0].copy(anonymousId = it)) }
            NetField(c, "pass0", R.string.settings_password, f.wifi[0].password) { c.fields = f.withWifi(0, f.wifi[0].copy(password = it)) }
        }
        for (i in 1..2) {
            val w = f.wifi[i]
            val (open, toggle) = rememberFold(w.ssid.isNotEmpty() || w.password.isNotEmpty(), c.errorField?.endsWith(i.toString()) == true)
            CollapsibleSection(stringResource(if (i == 1) R.string.settings_wifi_2 else R.string.settings_wifi_3), open, toggle) {
                NetField(c, "ssid$i", R.string.settings_ssid, w.ssid) { c.fields = f.withWifi(i, w.copy(ssid = it)) }
                NetField(c, "pass$i", R.string.settings_password, w.password) { c.fields = f.withWifi(i, w.copy(password = it)) }
            }
        }
        if (!sender) {
            val m = f.mqtt
            val (open, toggle) = rememberFold(m.broker.isNotEmpty(), c.errorField in setOf("broker", "port", "muser", "mpass"))
            CollapsibleSection(stringResource(R.string.settings_mqtt_title), open, toggle) {
                NetField(c, "broker", R.string.settings_broker, m.broker) { c.fields = f.copy(mqtt = m.copy(broker = it)) }
                NetField(c, "port", R.string.settings_mqtt_port, m.port, keyboard = KeyboardType.Number) { c.fields = f.copy(mqtt = m.copy(port = it)) }
                NetField(c, "muser", R.string.settings_user, m.user) { c.fields = f.copy(mqtt = m.copy(user = it)) }
                NetField(c, "mpass", R.string.settings_password, m.password) { c.fields = f.copy(mqtt = m.copy(password = it)) }
            }
        }
        MutedText(stringResource(if (sender) R.string.settings_setup_net_hint_sender else R.string.settings_setup_net_hint))
        WebastoCard {
            Field(
                stringResource(R.string.settings_setup_code), f.code, error = c.errorField == "code", mono = true, caps = true, enabled = !off,
            ) { c.fields = f.copy(code = it) }
            PrimaryButton(stringResource(R.string.settings_setup_run), full, enabled = !off) { c.startSetup(false) }
            SecondaryButton(stringResource(R.string.settings_setup_net_apply), full, enabled = !off) { if (c.checkNet()) ask = Ask.NET }
            DangerButton(stringResource(R.string.settings_setup_clear), full, enabled = !off) {
                // The code and its error check come first; the confirmation follows.
                if (webasto.protocol.Setup.codeErrors(f.code).isEmpty()) ask = Ask.CLEAR else c.startSetup(true)
            }
            LineText(c.setupLine)
        }
    }
    when (ask) {
        Ask.CLEAR -> ConfirmDialog(
            stringResource(R.string.settings_clear_title), stringResource(R.string.settings_clear_text), stringResource(R.string.settings_clear_ok),
            { ask = null; c.startSetup(true) }, { ask = null },
        )
        Ask.NET -> ConfirmDialog(
            stringResource(R.string.settings_net_title), stringResource(R.string.settings_net_text), stringResource(R.string.settings_net_ok),
            { ask = null; c.applyNet() }, { ask = null },
        )
        else -> {}
    }
}

// All setup fields are plain text on purpose (see README); they live in memory only and never in saved state.
@Composable
private fun NetField(c: SettingsController, field: String, label: Int, value: String, keyboard: KeyboardType? = null, set: (String) -> Unit) =
    Field(stringResource(label), value, keyboard = keyboard, error = c.errorField == field, set = set)

@Composable
internal fun VictronPage(c: SettingsController, onBack: () -> Unit) = SettingsDetail(stringResource(R.string.settings_victron), onBack) {
    val off = c.setupBusy || c.victronBusy || c.fwBusy
    WebastoCard {
        MutedText(stringResource(R.string.settings_victron_hint))
        Field(stringResource(R.string.settings_victron_key), c.victronKey, mono = true, enabled = !off) { c.victronKey = it }
        PrimaryButton(stringResource(R.string.settings_victron_send), full, enabled = !off) { c.sendVictron(false) }
        DangerButton(stringResource(R.string.settings_victron_clear), full, enabled = !off) { c.sendVictron(true) }
        LineText(c.victronLine)
    }
}

@Composable
internal fun LogPage(c: SettingsController, session: DeviceSession?, onBack: () -> Unit) {
    val busy = session.observe(false) { this.busy }
    DisposableEffect(session) { onDispose { c.logReset() } }
    val shown = remember(c.logLines, c.logFilter) { filterLines(c.logLines, c.logFilter) }
    val scroll = rememberScrollState()
    LaunchedEffect(shown.size) { scroll.scrollTo(scroll.maxValue) }
    val col = WebastoColors.current
    SettingsDetail(stringResource(R.string.settings_log), onBack) {
        WebastoCard {
            PrimaryButton(stringResource(if (c.logOn) R.string.settings_log_stop else R.string.settings_log_start), full) { c.toggleLog() }
            MutedText(stringResource(R.string.settings_log_hint))
        }
        WebastoCard {
            CardTitle(stringResource(R.string.settings_log_console_title))
            Row(full, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryButton("status", Modifier.weight(1f), enabled = c.logOn && !busy) { c.sendConsole("status") }
                SecondaryButton("can", Modifier.weight(1f), enabled = c.logOn && !busy) { c.sendConsole("can") }
                DangerButton("can wake", Modifier.weight(1f), enabled = c.logOn && !busy) { c.sendConsole("can wake") }
            }
            Field(stringResource(R.string.settings_log_console), c.consoleText, mono = true, enabled = c.logOn) { c.consoleText = it }
            SecondaryButton(stringResource(R.string.settings_log_send), full, enabled = c.logOn && !busy && c.consoleText.isNotBlank()) {
                c.sendConsole(c.consoleText)
                c.consoleText = ""
            }
            LineText(c.consoleLine)
        }
        WebastoCard {
            Field(stringResource(R.string.settings_log_filter), c.logFilter, mono = true) { c.logFilter = it }
            val shape = RoundedCornerShape(WebastoDims.inputRadius)
            Box(full.heightIn(min = 120.dp, max = 360.dp).background(col.bg, shape).border(1.dp, col.border, shape).verticalScroll(scroll).padding(10.dp)) {
                Text(shown.joinToString("\n"), style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp))
            }
        }
    }
}

@Composable
internal fun FirmwarePage(c: SettingsController, info: Info?, session: DeviceSession?, onBack: () -> Unit) {
    val busy = session.observe(false) { this.busy }
    val state = session.observe<ConnState>(ConnState.Disconnected()) { this.state }
    val status = session.observe<StatusSample?>(null) { this.status }
    val ota by c.ota.collectAsState()
    var ask by remember { mutableStateOf(false) }
    var askOta by remember { mutableStateOf(false) }
    val connected = state is ConnState.Ready
    val heater = heaterRunning(status?.status)
    val installed = info?.fw.orEmpty()
    val latest = ota.latest
    val newer = latest != null && FwVersion.isUpdate(installed, latest)
    val idle = !ota.active && !c.fwBusy && !c.setupBusy && !c.victronBusy && !busy
    SettingsDetail(stringResource(R.string.settings_firmware), onBack) {
        WebastoCard {
            info?.let {
                val role = stringResource(if (it.role == Role.SENDER) R.string.settings_role_sender else R.string.settings_role_receiver)
                Text(stringResource(R.string.settings_firmware_info, role, it.fw.ifEmpty { "?" }), style = MaterialTheme.typography.titleSmall)
            }
            MutedText(stringResource(R.string.settings_firmware_hint))
            PrimaryButton(stringResource(R.string.settings_firmware_run), full, enabled = !c.fwBusy && !c.setupBusy && !busy && !ota.active) { ask = true }
            LineText(c.fwLine)
        }
        WebastoCard {
            CardTitle(stringResource(R.string.ota_title))
            Text(stringResource(R.string.ota_installed, installed.ifEmpty { "?" }))
            if (latest != null) Text(stringResource(R.string.ota_latest, latest))
            if (heater && !ota.active) {
                val col = WebastoColors.current
                Text(stringResource(R.string.ota_heater), color = col.err)
            }
            if (ota.run == OtaRun.SENDING || ota.run == OtaRun.FINISHING || ota.run == OtaRun.RESTARTING) {
                LinearProgressIndicator(progress = { if (ota.total > 0) (ota.sent.toFloat() / ota.total).coerceIn(0f, 1f) else 0f }, modifier = full)
            } else if (ota.active) {
                LinearProgressIndicator(modifier = full)
            }
            ota.message?.let {
                val col = WebastoColors.current
                Text(it.text(), color = when (ota.tone) { Tone.ERR -> col.err; Tone.OK -> col.ok; Tone.NEUTRAL -> col.text })
            }
            if (ota.active) {
                if (ota.cancellable) SecondaryButton(stringResource(R.string.ota_cancel), full) { c.cancelOta() }
            } else {
                SecondaryButton(stringResource(R.string.ota_check), full, enabled = connected && idle) { c.checkOta() }
                if (newer) PrimaryButton(stringResource(R.string.ota_install), full, enabled = connected && idle && !heater) { askOta = true }
            }
            MutedText(stringResource(R.string.ota_hint))
        }
    }
    if (ask) ConfirmDialog(
        stringResource(R.string.settings_firmware_title), stringResource(R.string.settings_firmware_text), stringResource(R.string.settings_firmware_ok),
        { ask = false; c.startUpdate() }, { ask = false },
    )
    if (askOta) ConfirmDialog(
        stringResource(R.string.ota_confirm_title), stringResource(R.string.ota_confirm_text, latest.orEmpty()), stringResource(R.string.ota_confirm_ok),
        { askOta = false; c.startOta() }, { askOta = false },
    )
}

private enum class TxMode { AUTO, FIXED }

// TX power: the level in large type, then Auto or a fixed level. Auto sends at once. A fixed level is picked with the
// quick levels (they send at once) or the slider and Setzen. Levels above the legal 10 dBm ask first.
@Composable
internal fun TxPage(c: SettingsController, session: DeviceSession?, state: ConnState, onBack: () -> Unit) {
    val status = session.observe<StatusSample?>(null) { this.status }
    val busy = session.observe(false) { this.busy }
    val connected = state is ConnState.Ready
    val st = status?.status
    val tx = txControlState(st?.txDbm, c.txPending, connected, busy || c.txBusy, st?.txAuto == true)
    var confirm by remember { mutableStateOf<Int?>(null) }
    var manual by rememberSaveable { mutableStateOf(false) }
    val dec = if (Locale.getDefault().language == "de") ',' else '.'
    fun request(dbm: Int) { if (txStep(dbm) == TxStep.CONFIRM) confirm = dbm else c.sendTx(dbm) }
    val auto = tx.autoPressed && !manual
    val col = WebastoColors.current
    SettingsDetail(stringResource(R.string.settings_tx_title), onBack) {
        WebastoCard {
            MutedText(stringResource(R.string.settings_tx_device, if (connected) stringResource(if (session?.role == Role.SENDER) R.string.settings_role_sender else R.string.settings_role_receiver) else "-"))
            Text(stringResource(R.string.settings_tx_dbm, tx.value), style = WebastoType.target)
            val current = tx.current
            MutedText(
                "≈ " + Commands.txMilliwattText(tx.value, dec) + " mW" +
                    (if (tx.auto && c.txPending == null) " · " + stringResource(R.string.settings_tx_auto_now, tx.value) else "") +
                    (if (current != null && current != tx.value) " · " + stringResource(R.string.settings_tx_current, current) else ""),
            )
            if (tx.aboveLegal) Text(stringResource(R.string.settings_tx_over), color = col.err)
            if (!connected) MutedText(stringResource(R.string.settings_tx_offline))
        }
        WebastoCard {
            SegmentedChoice(
                listOf(TxMode.AUTO to stringResource(R.string.settings_tx_chip_auto), TxMode.FIXED to stringResource(R.string.settings_tx_mode_fixed)),
                if (!connected) null else if (auto) TxMode.AUTO else TxMode.FIXED, enabled = !tx.autoDisabled,
            ) {
                if (it == TxMode.AUTO) { manual = false; if (!tx.autoPressed) request(0) } else manual = true
            }
            if (!auto) {
                Slider(
                    value = tx.value.toFloat(), onValueChange = { c.txPending = it.roundToInt() }, enabled = !tx.disabled,
                    valueRange = Commands.TX_DBM_MIN.toFloat()..Commands.TX_DBM_MAX.toFloat(), steps = Commands.TX_DBM_MAX - Commands.TX_DBM_MIN - 1,
                    colors = SliderDefaults.colors(thumbColor = col.accent, activeTrackColor = col.accent, inactiveTrackColor = col.border, activeTickColor = col.accentText, inactiveTickColor = col.muted),
                )
                Row(full, horizontalArrangement = Arrangement.SpaceBetween) {
                    MutedText(stringResource(R.string.settings_tx_dbm, Commands.TX_DBM_MIN))
                    MutedText(stringResource(R.string.settings_tx_dbm, Commands.TX_DBM_MAX))
                }
                SegmentedChoice(
                    tx.chips.map { chip ->
                        chip.dbm to when (chip.dbm) {
                            2 -> stringResource(R.string.settings_tx_chip_min)
                            10 -> stringResource(R.string.settings_tx_chip_default)
                            else -> stringResource(R.string.settings_tx_chip_power)
                        }
                    },
                    tx.chips.firstOrNull { it.pressed }?.dbm, enabled = !tx.disabled,
                ) { request(it) }
                PrimaryButton(stringResource(R.string.settings_tx_set), full, enabled = tx.canSet) { request(tx.value) }
            }
            LineText(c.txLine)
        }
        MutedText((if (connected && tx.current == null) stringResource(R.string.settings_tx_no_display) + " " else "") + stringResource(R.string.settings_tx_hint))
    }
    confirm?.let { dbm ->
        ConfirmDialog(
            stringResource(R.string.settings_tx_confirm_title, dbm),
            stringResource(R.string.settings_tx_confirm_text, dbm, Commands.txMilliwattText(dbm, dec)),
            stringResource(R.string.settings_tx_confirm_ok, dbm),
            { confirm = null; c.sendTx(dbm) }, { confirm = null },
        )
    }
}
