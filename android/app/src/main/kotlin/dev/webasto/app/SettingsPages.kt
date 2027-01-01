package dev.webasto.app

import android.app.Activity
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import webasto.protocol.randomPassphrase

// Detail pages of Verbindung, Weiterleitung and App. The pages of the unit (setup, TX power, ...) are in SettingsUnitCards.kt.

private val full = Modifier.fillMaxWidth()

// ---------- Geräte ----------

@Composable
internal fun UnitsPage(
    c: SettingsController, s: SetupState, unit: UnitRole, a: Addresses, demo: Boolean, session: DeviceSession?,
    state: ConnState, info: webasto.protocol.Info?, onPermissions: () -> Unit, onAssociate: () -> Unit, onBack: () -> Unit,
) = SettingsDetail(stringResource(R.string.settings_device), onBack) {
    val ctx = LocalContext.current
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val got = if (r.resultCode == Activity.RESULT_OK)
            r.data?.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java) else null
        if (got != null) c.onUnitAssociated(got)
    }
    val status = session.observe<StatusSample?>(null) { this.status }
    val ref = a.of(unit)
    s.message?.let { WebastoCard { Text(it) } }
    if (demo) MutedText(stringResource(R.string.settings_device_demo))
    if (!s.permissionsGranted && !demo) WebastoCard {
        Text(stringResource(R.string.settings_permissions_missing), color = WebastoColors.current.err)
        PrimaryButton(stringResource(R.string.settings_permissions), full, onClick = onPermissions)
    }

    WebastoCard {
        if (!demo && (a.sender.address != null || a.light.address != null)) UnitChoice(c, unit, a)
        if (info != null) {
            val st = status?.status
            InfoRow(stringResource(R.string.settings_info_name), ref.name ?: bleName(info.role, ref.address))
            InfoRow(stringResource(R.string.settings_info_role), stringResource(roleNameRes(info.role)))
            InfoRow(stringResource(R.string.settings_info_transport), when (info.transport) {
                webasto.protocol.Transport.CAN -> "CAN"
                webasto.protocol.Transport.WBUS -> "W-BUS"
                else -> stringResource(R.string.settings_transport_none)
            })
            InfoRow(stringResource(R.string.settings_info_firmware), info.fw.ifEmpty { "?" })
            InfoRow(stringResource(R.string.settings_info_profile), webasto.protocol.Proto.PROFILE_VERSION.toString())
            ref.address?.let { InfoRow(stringResource(R.string.settings_info_mac), it) }
            st?.txDbm?.let { InfoRow(stringResource(R.string.settings_info_tx), txSettingText(it, st.txAuto == true)) }
            val expected = when (unit) {
                UnitRole.RECEIVER -> webasto.protocol.Role.RECEIVER
                UnitRole.SENDER -> webasto.protocol.Role.SENDER
                UnitRole.LIGHT -> webasto.protocol.Role.LIGHT
            }
            if (!demo && info.role != expected) Text(Say(Msg.WRONG_ROLE).text(), color = WebastoColors.current.err)
        } else if (ref.address != null || demo) {
            ref.address?.let { InfoRow(stringResource(R.string.settings_info_mac), it) }
        }
        InfoRow(stringResource(R.string.settings_info_connection), connectionText(state))
        if (!demo && ref.address == null) MutedText(stringResource(R.string.settings_no_unit))
        if (!demo && state !is ConnState.Ready && state !is ConnState.Connecting && state !is ConnState.Authenticating && ref.address != null) {
            SecondaryButton(stringResource(R.string.settings_reconnect), full) { c.reconnect() }
        }
    }

    WebastoCard {
        CardTitle(stringResource(R.string.settings_unit_receiver))
        Text(if (s.receiver != null) stringResource(R.string.settings_associated, s.receiver) else stringResource(R.string.settings_not_associated))
        val again = s.receiver != null
        val label = stringResource(if (again) R.string.settings_associate_again else R.string.settings_associate)
        if (again) SecondaryButton(label, full, onClick = onAssociate) else PrimaryButton(label, full, onClick = onAssociate)
    }

    WebastoCard {
        CardTitle(stringResource(R.string.settings_unit_sender))
        Text(if (a.sender.address != null) stringResource(R.string.settings_sender_associated, a.sender.address) else stringResource(R.string.settings_sender_not_associated))
        SecondaryButton(stringResource(if (a.sender.address != null) R.string.settings_sender_associate_again else R.string.settings_sender_associate), full) {
            val act = ctx.findActivity() ?: return@SecondaryButton
            c.associateUnit(UnitRole.SENDER, act, act.mainExecutor) { chooser.launch(IntentSenderRequest.Builder(it).build()) }
        }
        if (a.sender.address != null) DangerButton(stringResource(R.string.settings_sender_forget), full) { c.forgetUnit(UnitRole.SENDER) }
        if (c.assocRole == UnitRole.SENDER) LineText(c.assocLine)
    }

    WebastoCard {
        CardTitle(stringResource(R.string.settings_unit_light))
        Text(if (a.light.address != null) stringResource(R.string.settings_light_associated, a.light.address) else stringResource(R.string.settings_light_not_associated))
        MutedText(stringResource(R.string.light_asleep))
        SecondaryButton(stringResource(if (a.light.address != null) R.string.settings_light_associate_again else R.string.settings_light_associate), full) {
            val act = ctx.findActivity() ?: return@SecondaryButton
            c.associateUnit(UnitRole.LIGHT, act, act.mainExecutor) { chooser.launch(IntentSenderRequest.Builder(it).build()) }
        }
        if (a.light.address != null) DangerButton(stringResource(R.string.settings_light_forget), full) { c.forgetUnit(UnitRole.LIGHT) }
        if (c.assocRole == UnitRole.LIGHT) LineText(c.assocLine)
    }
    MutedText(stringResource(R.string.settings_device_hint))
}

// ---------- Zugang ----------

@Composable
internal fun AccessPage(c: SettingsController, s: SetupState, d: SettingsDraft, onSaveKey: (String) -> Unit, state: ConnState, onBack: () -> Unit) =
    SettingsDetail(stringResource(R.string.settings_access), onBack) {
        val keys = remember(s.busy, c.keyRev) { c.keyState() }
        WebastoCard {
            Text(stringResource(when {
                keys.ble && keys.lora -> R.string.settings_key_stored
                keys.ble -> R.string.settings_keys_ble_only
                else -> R.string.settings_key_not_stored
            }))
            if (state is ConnState.Failed && state.reason == FailReason.WRONG_PASSPHRASE) {
                Text(stringResource(R.string.settings_access_wrong), color = WebastoColors.current.err)
            }
        }
        WebastoCard {
            Field(stringResource(R.string.settings_passphrase_label), d.passphrase, keyboard = KeyboardType.Ascii) { c.markGenerated(false); d.onPassphrase(it) }
            if (c.generated) Text(stringResource(R.string.settings_access_generated))
            PrimaryButton(stringResource(R.string.settings_passphrase_save), full, enabled = !s.busy) {
                onSaveKey(d.passphrase)
                // A generated passphrase stays visible: it is not stored and the other phone and the devices need it.
                if (!c.generated) d.onPassphrase("")
            }
            SecondaryButton(stringResource(R.string.settings_access_generate), full) { d.onPassphrase(randomPassphrase()); c.markGenerated(true) }
            LineText(c.accessLine)
        }
        MutedText(stringResource(R.string.settings_access_hint))
        DangerButton(stringResource(R.string.settings_access_forget), full, enabled = keys.ble || keys.lora) { d.onPassphrase(""); c.forgetKeys() }
    }

// ---------- Weiterleitung ----------

@Composable
internal fun ForwardingPage(s: SetupState, d: SettingsDraft, onSave: (ForwardingForm, Boolean) -> Unit, onSendNow: () -> Unit, onBack: () -> Unit) =
    SettingsDetail(stringResource(R.string.settings_forwarding), onBack) {
        val f = d.form
        val col = WebastoColors.current
        WebastoCard {
            CardTitle(stringResource(R.string.settings_nextcloud))
            Field(stringResource(R.string.settings_nc_url), f.ncUrl) { d.onForm(f.copy(ncUrl = it)) }
            NextcloudLoginControls(d)
            Field(stringResource(R.string.settings_nc_user), f.ncUser) { d.onForm(f.copy(ncUser = it)) }
            Field(stringResource(R.string.settings_nc_password), f.ncPassword, secret = true) { d.onForm(f.copy(ncPassword = it)) }
            Field(stringResource(R.string.settings_nc_table), f.ncTable, keyboard = KeyboardType.Number) { d.onForm(f.copy(ncTable = it)) }
            Row(
                Modifier.fillMaxWidth().heightIn(min = WebastoDims.buttonHeight).toggleable(d.sendOld, role = Role.Checkbox, onValueChange = d.onSendOld),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Checkbox(checked = d.sendOld, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = col.accent, checkmarkColor = col.accentText, uncheckedColor = col.muted))
                Text(stringResource(R.string.settings_nc_send_old))
            }
        }
        WebastoCard {
            CardTitle(stringResource(R.string.settings_mqtt))
            Field(stringResource(R.string.settings_mqtt_host), f.mqttHost) { d.onForm(f.copy(mqttHost = it)) }
            Field(stringResource(R.string.settings_mqtt_port), f.mqttPort, keyboard = KeyboardType.Number) { d.onForm(f.copy(mqttPort = it)) }
            Row(
                Modifier.fillMaxWidth().heightIn(min = WebastoDims.buttonHeight).toggleable(f.mqttTls, role = Role.Switch) { d.onForm(f.copy(mqttTls = it)) },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Switch(checked = f.mqttTls, onCheckedChange = null, colors = webastoSwitchColors())
                Text(stringResource(R.string.settings_mqtt_tls))
            }
            Field(stringResource(R.string.settings_mqtt_user), f.mqttUser) { d.onForm(f.copy(mqttUser = it)) }
            Field(stringResource(R.string.settings_mqtt_password), f.mqttPassword, secret = true) { d.onForm(f.copy(mqttPassword = it)) }
            Field(stringResource(R.string.settings_mqtt_base), f.mqttBase) { d.onForm(f.copy(mqttBase = it)) }
        }
        PrimaryButton(stringResource(R.string.settings_save), full, enabled = !s.busy) { onSave(f, d.sendOld) }
        SecondaryButton(stringResource(R.string.settings_send_now), full, enabled = !s.busy, onClick = onSendNow)
        s.forwardingMessage?.let { Text(it) }
        MutedText(stringResource(R.string.settings_forwarding_hint))
    }

// Login Flow v2: the browser signs in and Nextcloud hands the app a new app password, which fills the form fields.
@Composable
private fun NextcloudLoginControls(d: SettingsDraft) {
    val ctx = LocalContext.current
    val login = remember { NextcloudLogin.of(ctx) }
    val st by login.state.collectAsState()
    val col = WebastoColors.current
    val app = ctx.applicationContext
    val open = { url: String ->
        runCatching { app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }
    LaunchedEffect(st.run) {
        if (st.run == LoginRun.DONE) login.consume(d.form.ncUrl)?.let { r -> d.onForm(d.form.copy(ncUser = r.user, ncPassword = r.appPassword)) }
    }
    if (st.busy) LinearProgressIndicator(modifier = full)
    st.message?.let { Text(it.text(ctx), color = when (st.tone) { Tone.ERR -> col.err; Tone.OK -> col.ok; Tone.NEUTRAL -> col.text }) }
    if (st.run == LoginRun.WAITING) {
        st.openUrl?.let { url -> SecondaryButton(stringResource(R.string.nclogin_reopen), full) { open(url) } }
        SecondaryButton(stringResource(R.string.nclogin_cancel), full) { login.cancel() }
    } else {
        SecondaryButton(stringResource(R.string.nclogin_button), full, enabled = !st.busy) { login.start(d.form.ncUrl, open) }
    }
    MutedText(stringResource(R.string.nclogin_hint))
}

// ---------- Anzeige, App ----------

@Composable
internal fun DisplayPage(c: SettingsController, theme: ThemeChoice, onTheme: (ThemeChoice) -> Unit, onBack: () -> Unit) =
    SettingsDetail(stringResource(R.string.settings_display), onBack) {
        WebastoCard {
            CardTitle(stringResource(R.string.settings_theme))
            SegmentedChoice(
                ThemeChoice.entries.map { it to stringResource(if (it == ThemeChoice.Night) R.string.settings_theme_night_short else themeLabel(it)) },
                theme, onSelect = onTheme,
            )
            MutedText(stringResource(R.string.settings_theme_hint))
        }
        WebastoCard {
            CardTitle(stringResource(R.string.settings_language))
            SegmentedChoice(AppLanguage.entries.map { it to stringResource(languageLabel(it)) }, c.language) { c.chooseLanguage(it) }
        }
    }

private const val REPOSITORY = "https://github.com/universam1/webasto-lora-remote-ctrl"

@Composable
internal fun AboutPage(c: SettingsController, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var bulk by remember { mutableStateOf(false) }
    if (bulk) {
        BulkTestPage(c) { bulk = false }
        return
    }
    SettingsDetail(stringResource(R.string.settings_about), onBack) {
        WebastoCard {
            InfoRow(stringResource(R.string.settings_app_version), appVersion())
            SecondaryButton(stringResource(R.string.settings_app_repository), full) {
                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(REPOSITORY)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }
        AppUpdateCard()
        if (remember { ctx.isDebuggable() }) SettingsGroup(null) {
            row { SettingsRow(WebastoIcons.Flask, stringResource(R.string.settings_bulk), stringResource(R.string.settings_bulk_sum)) { bulk = true } }
        }
    }
}

@Composable
private fun AppUpdateCard() {
    val ctx = LocalContext.current
    val updater = remember { AppUpdater.of(ctx) }
    val st by updater.state.collectAsState()
    val col = WebastoColors.current
    WebastoCard {
        CardTitle(stringResource(R.string.appupdate_title))
        if (st.busy) LinearProgressIndicator(modifier = full)
        st.message?.let { Text(it.text(ctx), color = when (st.tone) { Tone.ERR -> col.err; Tone.OK -> col.ok; Tone.NEUTRAL -> col.text }) }
        if (st.cancellable) SecondaryButton(stringResource(R.string.ota_cancel), full) { updater.cancel() }
        if (st.latest != null && st.run != AppRun.CHECKING) PrimaryButton(stringResource(R.string.appupdate_install), full, enabled = !st.busy) { updater.install() }
        if (st.needsPermission) SecondaryButton(stringResource(R.string.appupdate_permission), full) {
            runCatching { ctx.startActivity(SystemApkInstaller.permissionIntent(ctx)) }
        }
        SecondaryButton(stringResource(R.string.appupdate_check), full, enabled = !st.busy) { updater.check() }
    }
}
