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

private val full = Modifier.fillMaxWidth()

@Composable
internal fun SetupPage(c: SettingsController, unit: UnitRole, info: Info?, onBack: () -> Unit) {
    val keys = remember(c.keyRev) { c.keyState() }
    var askClear by remember { mutableStateOf(false) }
    val light = unit == UnitRole.LIGHT || info?.role == Role.LIGHT
    val sender = unit == UnitRole.SENDER || info?.role == Role.SENDER
    val role = if (light) R.string.settings_role_light else if (sender) R.string.settings_role_sender else R.string.settings_role_receiver
    val off = c.setupBusy || c.victronBusy
    SettingsDetail(stringResource(R.string.settings_setup), onBack) {
        WebastoCard {
            Text(stringResource(R.string.settings_setup_target, stringResource(role)), style = MaterialTheme.typography.titleSmall)
            MutedText(stringResource(if (light) R.string.settings_setup_intro_light else R.string.settings_setup_intro))
            Text(stringResource(when {
                light && keys.ble -> R.string.settings_setup_keys_light
                light -> R.string.settings_setup_keys_none
                keys.ble && keys.lora -> R.string.settings_setup_keys_both
                keys.ble -> R.string.settings_setup_keys_ble
                else -> R.string.settings_setup_keys_none
            }))
        }
        WebastoCard {
            if (!light) Field(
                stringResource(R.string.settings_setup_code), c.setupCode, error = c.errorField == "code", mono = true, caps = true, enabled = !off,
            ) { c.setupCode = it }
            PrimaryButton(stringResource(R.string.settings_setup_run), full, enabled = !off) { c.startSetup(false) }
            DangerButton(stringResource(R.string.settings_setup_clear), full, enabled = !off) {
                // The code and its error check come first; the confirmation follows.
                if (light || webasto.protocol.Setup.codeErrors(c.setupCode).isEmpty()) askClear = true else c.startSetup(true)
            }
            LineText(c.setupLine)
        }
    }
    if (askClear) ConfirmDialog(
        stringResource(R.string.settings_clear_title), stringResource(if (light) R.string.settings_clear_text_light else R.string.settings_clear_text), stringResource(R.string.settings_clear_ok),
        { askClear = false; c.startSetup(true) }, { askClear = false },
    )
}

@Composable
internal fun VictronPage(c: SettingsController, onBack: () -> Unit) = SettingsDetail(stringResource(R.string.settings_victron), onBack) {
    val off = c.setupBusy || c.victronBusy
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
    var askOta by remember { mutableStateOf(false) }
    val connected = state is ConnState.Ready
    val heater = heaterRunning(status?.status)
    val installed = info?.fw.orEmpty()
    val latest = ota.latest
    val newer = latest != null && FwVersion.isUpdate(installed, latest)
    val idle = !ota.active && !c.setupBusy && !c.victronBusy && !busy
    SettingsDetail(stringResource(R.string.settings_firmware), onBack) {
        WebastoCard {
            info?.let {
                val role = stringResource(roleNameRes(it.role))
                Text(stringResource(R.string.settings_firmware_info, role, it.fw.ifEmpty { "?" }), style = MaterialTheme.typography.titleSmall)
            }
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
