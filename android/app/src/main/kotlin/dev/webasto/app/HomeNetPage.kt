package dev.webasto.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Heimnetz: the WiFi name that tells the app the phone is at home, and what Android needs to hand that name out.
@Composable
internal fun HomeNetPage(onBack: () -> Unit) = SettingsDetail(stringResource(R.string.home_title), onBack) {
    val ctx = LocalContext.current
    val col = WebastoColors.current
    val scope = rememberCoroutineScope()
    var rev by remember { mutableIntStateOf(0) }
    var denied by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf<HomeReading?>(null) }
    var ssid by remember { mutableStateOf(HomeNet.configured(ctx)) }
    var ride by remember { mutableStateOf(HomeNet.rideSwitch(ctx)) }

    val owner = ctx.findActivity() as? LifecycleOwner
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) rev++ }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        denied = res[Manifest.permission.ACCESS_FINE_LOCATION] != true
        rev++
    }
    val granted = remember(rev) { HomeNet.permitted(ctx) }
    val locationOn = remember(rev) { HomeNet.locationOn(ctx) }
    val last = remember(rev) { HomeNet.lastLine(ctx) }
    val full = Modifier.fillMaxWidth()

    WebastoCard {
        Field(stringResource(R.string.home_ssid_label), ssid) { ssid = it; HomeNet.setConfigured(ctx, it) }
        MutedText(stringResource(if (ssid.isBlank()) R.string.home_off_hint else R.string.home_ssid_hint))
    }

    WebastoCard {
        Row(
            Modifier.fillMaxWidth().heightIn(min = WebastoDims.buttonHeight).toggleable(ride && ssid.isNotBlank(), enabled = ssid.isNotBlank(), role = Role.Switch) {
                ride = it
                HomeNet.setRideSwitch(ctx, it)
            },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Switch(checked = ride && ssid.isNotBlank(), onCheckedChange = null, enabled = ssid.isNotBlank(), colors = webastoSwitchColors())
            Text(stringResource(R.string.home_ride))
        }
        MutedText(stringResource(R.string.home_ride_hint))
    }

    WebastoCard {
        CardTitle(stringResource(R.string.home_permission_title))
        InfoRow(stringResource(R.string.home_permission), stringResource(if (granted) R.string.home_granted else R.string.home_missing))
        InfoRow(stringResource(R.string.home_location_switch), stringResource(if (locationOn) R.string.home_on else R.string.home_off))
        if (!granted) {
            MutedText(stringResource(R.string.home_rationale))
            PrimaryButton(stringResource(R.string.home_ask), full) { ask.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) }
            if (denied) {
                Text(stringResource(R.string.home_denied_hint), color = col.err)
                SecondaryButton(stringResource(R.string.home_app_settings), full) {
                    runCatching {
                        ctx.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
            }
        }
        if (!locationOn) {
            Text(stringResource(R.string.home_location_hint), color = col.err)
            SecondaryButton(stringResource(R.string.home_location_settings), full) {
                runCatching { ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }
    }

    WebastoCard {
        SecondaryButton(stringResource(R.string.home_check), full, enabled = !busy && ssid.isNotBlank()) {
            busy = true
            scope.launch {
                checked = withContext(Dispatchers.IO) { HomeNet.read(ctx) }
                busy = false
            }
        }
        checked?.let { r ->
            Text(homeStateText(r), color = if (r.onHome) col.ok else col.text)
        }
        last?.let { (line, ms) ->
            MutedText(stringResource(R.string.home_last, DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms)), line))
        } ?: MutedText(stringResource(R.string.home_last_none))
        MutedText(stringResource(R.string.home_background_hint))
    }
}

@Composable
private fun homeStateText(r: HomeReading): String = when (r.state) {
    SsidState.OFF -> stringResource(R.string.home_state_off)
    SsidState.DENIED -> stringResource(R.string.home_state_denied)
    SsidState.NONE -> stringResource(R.string.home_state_none)
    SsidState.UNKNOWN -> stringResource(R.string.home_state_unknown)
    SsidState.KNOWN -> stringResource(if (r.onHome) R.string.home_state_home else R.string.home_state_other, r.ssid.orEmpty())
}

// The one line summary of the row in the list.
@Composable
internal fun homeSummary(ssid: String, granted: Boolean): String = when {
    ssid.isEmpty() -> stringResource(R.string.home_sum_off)
    !granted -> stringResource(R.string.home_sum_missing, ssid)
    else -> ssid
}
