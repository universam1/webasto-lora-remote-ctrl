package dev.webasto.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Column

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

// Einstellungen: setup, forwarding, display.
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
) = ScreenList(state) {
    item { SetupCard(setup, draft, onSaveKey, onPermissions, onAssociate) }
    item { ForwardingCard(setup, draft, onSaveForwarding, onSendNow) }
    item { DisplayCard(theme, onTheme) }
}

@Composable
private fun SetupCard(s: SetupState, d: SettingsDraft, onSaveKey: (String) -> Unit, onPermissions: () -> Unit, onAssociate: () -> Unit) =
    WebastoCard {
        CardTitle(stringResource(R.string.settings_setup))
        Field(stringResource(R.string.settings_passphrase_label), d.passphrase, keyboard = KeyboardType.Ascii, set = d.onPassphrase)
        PrimaryButton(stringResource(R.string.settings_passphrase_save), enabled = !s.busy) { onSaveKey(d.passphrase); d.onPassphrase("") }
        Text(stringResource(if (s.keyStored) R.string.settings_key_stored else R.string.settings_key_not_stored))

        Text(stringResource(if (s.permissionsGranted) R.string.settings_permissions_ok else R.string.settings_permissions_missing))
        if (!s.permissionsGranted) SecondaryButton(stringResource(R.string.settings_permissions), onClick = onPermissions)

        Text(if (s.receiver != null) stringResource(R.string.settings_associated, s.receiver) else stringResource(R.string.settings_not_associated))
        SecondaryButton(stringResource(if (s.receiver != null) R.string.settings_associate_again else R.string.settings_associate), onClick = onAssociate)

        s.message?.let { Text(it) }
    }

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

@Composable
private fun DisplayCard(theme: ThemeChoice, onTheme: (ThemeChoice) -> Unit) = WebastoCard {
    val c = WebastoColors.current
    CardTitle(stringResource(R.string.settings_display))
    MutedText(stringResource(R.string.settings_theme))
    Column(Modifier.selectableGroup()) {
        for (choice in ThemeChoice.entries) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = WebastoDims.buttonHeight)
                    .selectable(selected = choice == theme, role = Role.RadioButton, onClick = { onTheme(choice) }),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RadioButton(selected = choice == theme, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = c.accent, unselectedColor = c.muted))
                Text(stringResource(themeLabel(choice)))
            }
        }
    }
}

private fun themeLabel(c: ThemeChoice) = when (c) {
    ThemeChoice.System -> R.string.settings_theme_system
    ThemeChoice.Light -> R.string.settings_theme_light
    ThemeChoice.Dark -> R.string.settings_theme_dark
    ThemeChoice.Night -> R.string.settings_theme_night
}

@Composable
private fun Field(label: String, value: String, secret: Boolean = false, keyboard: KeyboardType? = null, set: (String) -> Unit) = OutlinedTextField(
    value = value, onValueChange = set, label = { Text(label) }, singleLine = true,
    shape = MaterialTheme.shapes.small,
    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
    keyboardOptions = KeyboardOptions(keyboardType = keyboard ?: if (secret) KeyboardType.Password else KeyboardType.Uri),
    modifier = Modifier.fillMaxWidth(),
)
