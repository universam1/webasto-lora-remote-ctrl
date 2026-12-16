package dev.webasto.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import webasto.protocol.Info
import webasto.protocol.Role
import webasto.protocol.filterLines
import webasto.protocol.txControlState

// Cards that act on the selected unit: Gerät einrichten, Victron, Log, Firmware, Sendeleistung.

private enum class Ask { CLEAR, NET, UPDATE }

@Composable
internal fun SetupCard(c: SettingsController, unit: UnitRole, info: Info?) {
    val keys = remember(c.keyRev) { c.keyState() }
    val f = c.fields
    var ask by remember { mutableStateOf<Ask?>(null) }
    val sender = unit == UnitRole.SENDER || info?.role == Role.SENDER
    val off = c.setupBusy || c.victronBusy || c.fwBusy
    WebastoCard {
        CardTitle(stringResource(R.string.settings_setup))
        MutedText(stringResource(R.string.settings_setup_intro))
        Text(stringResource(R.string.settings_setup_keys), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(when {
            keys.ble && keys.lora -> R.string.settings_setup_keys_both
            keys.ble -> R.string.settings_setup_keys_ble
            else -> R.string.settings_setup_keys_none
        }))
        Text(stringResource(R.string.settings_setup_net), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.settings_wifi_1), style = MaterialTheme.typography.titleSmall)
        NetField(c, "ssid0", R.string.settings_ssid, f.wifi[0].ssid) { c.fields = f.withWifi(0, f.wifi[0].copy(ssid = it)) }
        NetField(c, "user0", R.string.settings_user, f.wifi[0].user) { c.fields = f.withWifi(0, f.wifi[0].copy(user = it)) }
        NetField(c, "anon0", R.string.settings_anonymous, f.wifi[0].anonymousId) { c.fields = f.withWifi(0, f.wifi[0].copy(anonymousId = it)) }
        NetField(c, "pass0", R.string.settings_password, f.wifi[0].password) { c.fields = f.withWifi(0, f.wifi[0].copy(password = it)) }
        for (i in 1..2) {
            Text(stringResource(if (i == 1) R.string.settings_wifi_2 else R.string.settings_wifi_3), style = MaterialTheme.typography.titleSmall)
            NetField(c, "ssid$i", R.string.settings_ssid, f.wifi[i].ssid) { c.fields = f.withWifi(i, f.wifi[i].copy(ssid = it)) }
            NetField(c, "pass$i", R.string.settings_password, f.wifi[i].password) { c.fields = f.withWifi(i, f.wifi[i].copy(password = it)) }
        }
        if (!sender) {
            Text(stringResource(R.string.settings_mqtt_title), style = MaterialTheme.typography.titleSmall)
            NetField(c, "broker", R.string.settings_broker, f.mqtt.broker) { c.fields = f.copy(mqtt = f.mqtt.copy(broker = it)) }
            NetField(c, "port", R.string.settings_mqtt_port, f.mqtt.port, keyboard = KeyboardType.Number) { c.fields = f.copy(mqtt = f.mqtt.copy(port = it)) }
            NetField(c, "muser", R.string.settings_user, f.mqtt.user) { c.fields = f.copy(mqtt = f.mqtt.copy(user = it)) }
            NetField(c, "mpass", R.string.settings_password, f.mqtt.password) { c.fields = f.copy(mqtt = f.mqtt.copy(password = it)) }
        }
        MutedText(stringResource(if (sender) R.string.settings_setup_net_hint_sender else R.string.settings_setup_net_hint))
        Field(
            stringResource(R.string.settings_setup_code), f.code, error = c.errorField == "code", mono = true, caps = true, enabled = !off,
        ) { c.fields = f.copy(code = it) }
        PrimaryButton(stringResource(R.string.settings_setup_run), enabled = !off) { c.startSetup(false) }
        PrimaryButton(stringResource(R.string.settings_setup_net_apply), enabled = !off) { if (c.checkNet()) ask = Ask.NET }
        DangerButton(stringResource(R.string.settings_setup_clear), enabled = !off) {
            // The code and its error check come first, like in the PWA; the confirmation follows.
            if (webasto.protocol.Setup.codeErrors(f.code).isEmpty()) ask = Ask.CLEAR else c.startSetup(true)
        }
        LineText(c.setupLine)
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

@Composable
private fun NetField(c: SettingsController, field: String, label: Int, value: String, secret: Boolean = false, keyboard: KeyboardType? = null, set: (String) -> Unit) =
    Field(stringResource(label), value, secret = secret, keyboard = keyboard, error = c.errorField == field, set = set)

@Composable
internal fun VictronCard(c: SettingsController) {
    val off = c.setupBusy || c.victronBusy || c.fwBusy
    WebastoCard {
        CardTitle(stringResource(R.string.settings_victron))
        Field(stringResource(R.string.settings_victron_key), c.victronKey, mono = true, enabled = !off) { c.victronKey = it }
        PrimaryButton(stringResource(R.string.settings_victron_send), enabled = !off) { c.sendVictron(false) }
        DangerButton(stringResource(R.string.settings_victron_clear), enabled = !off) { c.sendVictron(true) }
        MutedText(stringResource(R.string.settings_victron_hint))
        LineText(c.victronLine)
    }
}

@Composable
internal fun LogCard(c: SettingsController, session: DeviceSession?) {
    val busy = session.observe(false) { this.busy }
    DisposableEffect(session) { onDispose { c.logReset() } }
    val shown = remember(c.logLines, c.logFilter) { filterLines(c.logLines, c.logFilter) }
    val scroll = rememberScrollState()
    LaunchedEffect(shown.size) { scroll.scrollTo(scroll.maxValue) }
    WebastoCard {
        CardTitle(stringResource(R.string.settings_log))
        PrimaryButton(stringResource(if (c.logOn) R.string.settings_log_stop else R.string.settings_log_start)) { c.toggleLog() }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryButton("status", Modifier.weight(1f), enabled = c.logOn && !busy) { c.sendConsole("status") }
            SecondaryButton("can", Modifier.weight(1f), enabled = c.logOn && !busy) { c.sendConsole("can") }
            DangerButton("can wake", enabled = c.logOn && !busy) { c.sendConsole("can wake") }
        }
        Field(stringResource(R.string.settings_log_console), c.consoleText, mono = true, enabled = c.logOn) { c.consoleText = it }
        SecondaryButton(stringResource(R.string.settings_log_send), enabled = c.logOn && !busy && c.consoleText.isNotBlank()) {
            c.sendConsole(c.consoleText)
            c.consoleText = ""
        }
        LineText(c.consoleLine)
        Field(stringResource(R.string.settings_log_filter), c.logFilter, mono = true) { c.logFilter = it }
        Box(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(scroll)) {
            Text(shown.joinToString("\n"), style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp))
        }
        MutedText(stringResource(R.string.settings_log_hint))
    }
}

@Composable
internal fun FirmwareCard(c: SettingsController, info: Info?, session: DeviceSession?) {
    val busy = session.observe(false) { this.busy }
    var ask by remember { mutableStateOf(false) }
    WebastoCard {
        CardTitle(stringResource(R.string.settings_firmware))
        info?.let {
            val role = stringResource(if (it.role == Role.SENDER) R.string.settings_role_sender else R.string.settings_role_receiver)
            MutedText(stringResource(R.string.settings_firmware_info, role, it.fw.ifEmpty { "?" }))
        }
        PrimaryButton(stringResource(R.string.settings_firmware_run), enabled = !c.fwBusy && !c.setupBusy && !busy) { ask = true }
        MutedText(stringResource(R.string.settings_firmware_hint))
        LineText(c.fwLine)
    }
    if (ask) ConfirmDialog(
        stringResource(R.string.settings_firmware_title), stringResource(R.string.settings_firmware_text), stringResource(R.string.settings_firmware_ok),
        { ask = false; c.startUpdate() }, { ask = false },
    )
}

@Composable
internal fun TxCard(c: SettingsController, session: DeviceSession?, state: ConnState) {
    val status = session.observe<StatusSample?>(null) { this.status }
    val busy = session.observe(false) { this.busy }
    val connected = state is ConnState.Ready
    val st = status?.status
    val tx = txControlState(st?.txDbm, c.txPending, connected, busy || c.txBusy, st?.txAuto == true)
    var confirm by remember { mutableStateOf<Int?>(null) }
    val dec = if (Locale.getDefault().language == "de") ',' else '.'
    fun request(dbm: Int) { if (txStep(dbm) == TxStep.CONFIRM) confirm = dbm else c.sendTx(dbm) }
    WebastoCard {
        CardTitle(stringResource(R.string.settings_tx))
        MutedText(stringResource(R.string.settings_tx_device, if (connected) stringResource(if (session?.role == Role.SENDER) R.string.settings_role_sender else R.string.settings_role_receiver) else "-"))
        val value = if (tx.auto && c.txPending == null) stringResource(R.string.settings_tx_auto_now, tx.value) else stringResource(R.string.settings_tx_dbm, tx.value)
        Text(value + " · " + Commands.txMilliwattText(tx.value, dec) + " mW", style = WebastoType.value)
        if (tx.aboveLegal) Text(stringResource(R.string.settings_tx_over), color = WebastoColors.current.err)
        val col = WebastoColors.current
        Slider(
            value = tx.value.toFloat(), onValueChange = { c.txPending = it.roundToInt() }, enabled = !tx.disabled,
            valueRange = Commands.TX_DBM_MIN.toFloat()..Commands.TX_DBM_MAX.toFloat(), steps = Commands.TX_DBM_MAX - Commands.TX_DBM_MIN - 1,
            colors = SliderDefaults.colors(thumbColor = col.accent, activeTrackColor = col.accent, inactiveTrackColor = col.border),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChipButton(stringResource(R.string.settings_tx_chip_auto), tx.autoPressed, !tx.autoDisabled, Modifier.weight(1f)) { request(0) }
            for (chip in tx.chips) {
                val label = when (chip.dbm) {
                    2 -> stringResource(R.string.settings_tx_chip_min)
                    10 -> stringResource(R.string.settings_tx_chip_default)
                    else -> stringResource(R.string.settings_tx_chip_power)
                }
                ChipButton(label, chip.pressed, !chip.disabled, Modifier.weight(1f)) { request(chip.dbm) }
            }
        }
        PrimaryButton(stringResource(R.string.settings_tx_set), enabled = tx.canSet) { request(tx.value) }
        MutedText((if (connected && tx.current == null) stringResource(R.string.settings_tx_no_display) + " " else "") + stringResource(R.string.settings_tx_hint))
        LineText(c.txLine)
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

// A quick choice of the TX card: accent while it is the current setting.
@Composable
private fun ChipButton(text: String, pressed: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    if (pressed) PrimaryButton(text, modifier, enabled, onClick) else SecondaryButton(text, modifier, enabled, onClick)
}
