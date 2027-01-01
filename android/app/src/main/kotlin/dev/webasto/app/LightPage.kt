package dev.webasto.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt
import kotlin.math.sqrt
import webasto.protocol.Light
import webasto.protocol.LightSetting
import webasto.protocol.LightStatus

private val full = Modifier.fillMaxWidth()

// The slider is quadratic, so that the low end has fine steps: position 0..1 is level 1..10000.
fun lightLevelOf(position: Float): Int = 1 + ((Light.LEVEL_MAX - 1) * position * position).roundToInt()

fun lightPositionOf(level: Int): Float = sqrt((level.coerceIn(1, Light.LEVEL_MAX) - 1).toFloat() / (Light.LEVEL_MAX - 1))

@Composable
internal fun LightPage(c: SettingsController, session: DeviceSession?, state: ConnState, onBack: () -> Unit) =
    SettingsDetail(stringResource(R.string.light_title), onBack) {
        val status = session.observe<LightStatus?>(null) { this.light }
        val info = session.observe<webasto.protocol.Info?>(null) { this.info }
        val busy = session.observe(false) { this.busy }
        val ready = state is ConnState.Ready
        val enabled = ready && !busy
        val col = WebastoColors.current
        val dec = if (Locale.getDefault().language == "de") ',' else '.'
        var draft by remember { mutableStateOf<Float?>(null) }
        var edit by remember { mutableStateOf<LightSetting?>(null) }

        // Every connection sets the light's clock, which the night window needs.
        val hasNight = status?.hasNight == true
        LaunchedEffect(ready && hasNight) {
            if (ready && hasNight) {
                val now = System.currentTimeMillis()
                c.sendLight(Cmd.lightClock((now + TimeZone.getDefault().getOffset(now)) / 1000))
            }
        }

        WebastoCard {
            InfoRow(stringResource(R.string.settings_info_connection), connectionText(state))
            if (info != null && info.role != webasto.protocol.Role.LIGHT) Text(Say(Msg.WRONG_ROLE).text(), color = col.err)
            if (!ready) {
                MutedText(stringResource(R.string.light_asleep))
                if (state !is ConnState.Connecting && state !is ConnState.Authenticating) {
                    SecondaryButton(stringResource(R.string.settings_reconnect), full) { c.reconnect() }
                }
            }
        }
        if (status == null) return@SettingsDetail

        WebastoCard {
            Row(
                full.heightIn(min = WebastoDims.buttonHeight).toggleable(status.on, enabled = enabled, role = Role.Switch) { on ->
                    c.sendLight(Cmd.lightSet(if (on) status.campLevel else 0))
                },
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(if (status.on) R.string.light_on else R.string.light_off), style = MaterialTheme.typography.titleMedium)
                Switch(status.on, onCheckedChange = null, enabled = enabled, colors = webastoSwitchColors())
            }
            val position = draft ?: lightPositionOf(if (status.on) status.level else status.campLevel)
            Text(stringResource(R.string.light_brightness, LightSetting.CAMP_LEVEL.format(lightLevelOf(position), dec)))
            Slider(
                value = position, onValueChange = { draft = it }, enabled = enabled,
                onValueChangeFinished = { draft?.let { c.sendLight(Cmd.lightSet(lightLevelOf(it))) }; draft = null },
                colors = SliderDefaults.colors(thumbColor = col.accent, activeTrackColor = col.accent, inactiveTrackColor = col.border),
            )
            SecondaryButton("100 %", full, enabled = enabled) { c.sendLight(Cmd.lightFull()) }
            if (status.doorOpen) MutedText(stringResource(if (status.doorBlocked) R.string.light_door_blocked else R.string.light_door_open))
            if (status.on) MutedText(stringResource(if (status.manual) R.string.light_mode_manual else R.string.light_mode_door))
            if (status.night) MutedText(stringResource(R.string.light_night))
            LineText(c.lightLine)
        }

        WebastoCard {
            CardTitle(stringResource(R.string.light_settings))
            for (s in LightSetting.entries.filter { status.hasNight || it < LightSetting.NIGHT_START }) {
                Row(full.heightIn(min = WebastoDims.buttonHeight).clickable(enabled = enabled, role = Role.Button) { edit = s }, verticalAlignment = Alignment.CenterVertically) {
                    InfoRow(stringResource(lightLabel(s)), lightValue(s, status[s], dec))
                }
            }
        }
        edit?.let { s ->
            var text by remember(s) { mutableStateOf(s.format(status[s], dec)) }
            val value = s.parse(text)
            AlertDialog(
                onDismissRequest = { edit = null }, containerColor = col.card, titleContentColor = col.text, textContentColor = col.text,
                title = { Text(stringResource(lightLabel(s))) },
                text = {
                    Field(
                        stringResource(R.string.light_range, lightValue(s, s.min, dec), lightValue(s, s.max, dec)), text,
                        keyboard = if (s.clock) KeyboardType.Text else KeyboardType.Decimal, error = value == null,
                    ) { text = it }
                },
                confirmButton = {
                    GhostButton(stringResource(R.string.settings_save)) {
                        if (value != null) { c.sendLight(Cmd.lightConfig(s, value)); edit = null }
                    }
                },
                dismissButton = { GhostButton(stringResource(R.string.settings_cancel)) { edit = null } },
            )
        }
    }

@Composable
private fun lightValue(s: LightSetting, value: Int, dec: Char): String {
    val unit = when (s) {
        LightSetting.DOOR_LEVEL, LightSetting.CAMP_LEVEL -> " %"
        LightSetting.DOOR_FADE_MS, LightSetting.CAMP_FADE_MS -> " ms"
        LightSetting.DOOR_TIMEOUT_MIN, LightSetting.MANUAL_TIMEOUT_MIN -> " min"
        LightSetting.MIN_PULSE_HZ -> " Hz"
        LightSetting.AWAKE_S -> " s"
        LightSetting.MIN_PULSE -> " × 50 ns"
        LightSetting.NIGHT_DOOR_LEVEL, LightSetting.NIGHT_CAMP_LEVEL -> " %"
        LightSetting.GAMMA, LightSetting.NIGHT_START, LightSetting.NIGHT_END -> ""
    }
    return s.format(value, dec) + unit
}

private fun lightLabel(s: LightSetting) = when (s) {
    LightSetting.DOOR_LEVEL -> R.string.light_set_door_level
    LightSetting.CAMP_LEVEL -> R.string.light_set_camp_level
    LightSetting.DOOR_FADE_MS -> R.string.light_set_door_fade
    LightSetting.CAMP_FADE_MS -> R.string.light_set_camp_fade
    LightSetting.GAMMA -> R.string.light_set_gamma
    LightSetting.DOOR_TIMEOUT_MIN -> R.string.light_set_door_timeout
    LightSetting.MANUAL_TIMEOUT_MIN -> R.string.light_set_manual_timeout
    LightSetting.MIN_PULSE_HZ -> R.string.light_set_pulse_rate
    LightSetting.AWAKE_S -> R.string.light_set_awake
    LightSetting.MIN_PULSE -> R.string.light_set_min_pulse
    LightSetting.NIGHT_START -> R.string.light_set_night_start
    LightSetting.NIGHT_END -> R.string.light_set_night_end
    LightSetting.NIGHT_DOOR_LEVEL -> R.string.light_set_night_door_level
    LightSetting.NIGHT_CAMP_LEVEL -> R.string.light_set_night_camp_level
}
