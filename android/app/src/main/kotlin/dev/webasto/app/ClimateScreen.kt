package dev.webasto.app

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

// Target and duration of the next session, kept in SharedPreferences (keys target and duration).
class ClimatePrefs(private val ctx: Context) {
    private val p get() = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE)
    fun target(): Int = ClimateLogic.targetOrDefault(p.getInt("target", 0))
    fun duration(): Int = ClimateLogic.durationOrDefault(p.getInt("duration", 0))
    fun saveTarget(v: Int) = p.edit().putInt("target", v).apply()
    fun saveDuration(v: Int) = p.edit().putInt("duration", v).apply()
}

// Klima: the running session as a ring, presets, the target dial, the duration of the next session and its buttons.
@Composable
fun ClimateScreen(state: LazyListState) = ScreenList(state) {
    item { ClimateContent() }
}

@Composable
private fun ClimateContent() {
    val ctx = LocalContext.current
    val lf = remember(LocalConfiguration.current) { LiveFormat.of(ctx) }
    val live = rememberLive()
    val now = rememberNow()
    val line by CommandRunner.shared.line.collectAsState()
    val prefs = remember { ClimatePrefs(ctx) }
    var target by remember { mutableIntStateOf(prefs.target()) }
    var duration by remember { mutableIntStateOf(prefs.duration()) }
    val setTarget = { v: Int -> target = ClimateLogic.clampTarget(v); prefs.saveTarget(target) }
    val setDuration = { v: Int -> duration = ClimateLogic.snapDuration(v); prefs.saveDuration(duration) }

    val sample = live.status
    val s = sample?.status
    val sum = remember(s, lf) { if (s != null && sample != null) stateSummary(s, sample.receivedAtMs, lf) else null }
    val canCommand = live.connected && !live.busy && live.session != null
    val run = { label: Int, cmd: Cmd -> live.session?.let { CommandRunner.shared.run(it, phrase(label), cmd) }; Unit }
    val matched = ClimateLogic.matchPreset(target, duration)

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WebastoDims.gap)) {
        LiveStaleBanner(live, now, lf)
        AdaptiveColumns({
            WebastoCard {
                ClimateRing(if (s != null && sum != null && sample != null) climateView(s, sum, sample.receivedAtMs, lf) else null)
            }
            WebastoCard {
                CardTitle(stringId(R.string.presets_title))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (p in ClimateLogic.PRESETS) {
                        ClimateChip(ClimateLogic.presetLabel(p).text(), matched == p.id) { setTarget(p.targetC); setDuration(p.durationMin) }
                    }
                }
            }
        }, {
            WebastoCard {
                CardTitle(stringId(R.string.target_title))
                ClimateDial(target, setTarget)
            }
            WebastoCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        phrase(R.string.session_title, ClimateLogic.durationLabel(duration, lf)).text(),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (m in ClimateLogic.DURATIONS) ClimateChip(phrase(R.string.dur_h, m / 60).text(), duration == m) { setDuration(m) }
                }
                DurationSlider(duration, setDuration)
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PrimaryButton(stringId(R.string.btn_climate_on), Modifier.weight(1f), canCommand) { run(R.string.btn_climate_on, climateStartCmd(target, duration)) }
                    SecondaryButton(stringId(R.string.btn_climate_off), Modifier.weight(1f), canCommand) { run(R.string.btn_climate_off, Cmd.climateOff()) }
                }
                if (line.kind != LineKind.IDLE) LiveCmdLine(line)
                if (!live.connected) MutedText(stringId(R.string.reason_not_connected))
                else if (live.busy) MutedText(stringId(R.string.reason_busy))
                MutedText(stringId(R.string.climate_hint), Modifier.padding(top = 4.dp))
            }
        })
    }
}

// Duration 10..480 min in steps of 10 (input range).
@Composable
private fun DurationSlider(duration: Int, onChange: (Int) -> Unit) {
    val c = WebastoColors.current
    Column {
        MutedText(stringId(R.string.fine_adjust))
        Slider(
            value = duration.toFloat(), onValueChange = { onChange(it.toInt()) },
            valueRange = ClimateLogic.MIN_MIN.toFloat()..ClimateLogic.MAX_MIN.toFloat(),
            steps = (ClimateLogic.MAX_MIN - ClimateLogic.MIN_MIN) / ClimateLogic.STEP_MIN - 1,
            colors = SliderDefaults.colors(
                thumbColor = c.accent, activeTrackColor = c.accent, inactiveTrackColor = c.border,
                activeTickColor = androidx.compose.ui.graphics.Color.Transparent, inactiveTickColor = androidx.compose.ui.graphics.Color.Transparent,
            ),
        )
    }
}
