package dev.webasto.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import webasto.logbook.HomeContext
import webasto.logbook.HomeFlags
import webasto.protocol.Trip

// What the phone could read about its WiFi. DENIED: no precise location permission. UNKNOWN: connected to a WiFi but the
// system hides the name (location switch off, or no access in the background). NONE: no WiFi. OFF: the setting is empty.
enum class SsidState { OFF, DENIED, NONE, UNKNOWN, KNOWN }

class HomeReading(val configured: String, val state: SsidState, val ssid: String?) {
    val onHome: Boolean get() = state == SsidState.KNOWN && HomeFlags.matches(configured, ssid)

    // The line that goes to logcat (tag HomeNet) and the app log, once per trip download.
    fun logLine(trips: Int): String {
        // Only the home name is written down; any other network is just "other".
        val name = when (state) {
            SsidState.KNOWN -> if (onHome) ssid else "other"
            SsidState.DENIED -> "denied"
            SsidState.UNKNOWN -> "unknown"
            SsidState.NONE -> "none"
            SsidState.OFF -> "off"
        }
        return "HOMENET ssid=$name home=$onHome trips=$trips"
    }
}

// The setting (SharedPreferences "ui", not part of the backup) and the read of the connected WiFi name.
object HomeNet {
    const val TAG = "HomeNet"
    private const val KEY_SSID = "homeSsid"
    private const val KEY_RIDE = "homeRide"
    private const val KEY_LAST = "homeLast"
    private const val KEY_LAST_MS = "homeLastMs"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("ui", Context.MODE_PRIVATE)

    // Never set: the default. Set to an empty text: the feature is off.
    fun configured(ctx: Context): String = prefs(ctx).getString(KEY_SSID, HomeFlags.DEFAULT_SSID) ?: HomeFlags.DEFAULT_SSID

    fun setConfigured(ctx: Context, ssid: String) = prefs(ctx).edit().putString(KEY_SSID, ssid.trim()).apply()

    // Ride-along ("Fahrt begleiten"): on unless switched off.
    fun rideSwitch(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_RIDE, true)

    fun setRideSwitch(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean(KEY_RIDE, on).apply()

    // Effective only with a home name.
    fun rideAlong(ctx: Context): Boolean = runCatching { rideSwitch(ctx) && configured(ctx).isNotEmpty() }.getOrDefault(false)

    fun permitted(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    // The system location switch: without it the SSID stays hidden although the permission is granted.
    fun locationOn(ctx: Context): Boolean = ctx.getSystemService(LocationManager::class.java)?.isLocationEnabled == true

    fun remember(ctx: Context, line: String, nowMs: Long) =
        prefs(ctx).edit().putString(KEY_LAST, line).putLong(KEY_LAST_MS, nowMs).apply()

    fun lastLine(ctx: Context): Pair<String, Long>? {
        val p = prefs(ctx)
        val line = p.getString(KEY_LAST, null) ?: return null
        return line to p.getLong(KEY_LAST_MS, 0L)
    }

    // Blocks up to timeoutMs, so never on the main thread. WifiInfo with the name comes from the transport info of a
    // network callback registered with FLAG_INCLUDE_LOCATION_INFO; getConnectionInfo is deprecated since API 31.
    // Never throws: a failure counts as a hidden name.
    fun read(ctx: Context, timeoutMs: Long = 1_500L): HomeReading {
        val want = runCatching { configured(ctx) }.getOrDefault("")
        return runCatching { readName(ctx, want, timeoutMs) }
            .onFailure { Log.w(TAG, "read failed: ${it.javaClass.simpleName}") }
            .getOrElse { HomeReading(want, SsidState.UNKNOWN, null) }
    }

    @Suppress("DEPRECATION")
    private fun readName(ctx: Context, want: String, timeoutMs: Long): HomeReading {
        if (want.isEmpty()) return HomeReading(want, SsidState.OFF, null)
        if (!permitted(ctx)) return HomeReading(want, SsidState.DENIED, null)
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return HomeReading(want, SsidState.NONE, null)
        val wifi = runCatching {
            cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        }.getOrDefault(false)
        if (!wifi) return HomeReading(want, SsidState.NONE, null)

        val raw = AtomicReference<String?>(null)
        val got = CountDownLatch(1)
        val cb = object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val info = caps.transportInfo as? WifiInfo ?: return
                raw.set(info.ssid)
                got.countDown()
            }
        }
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        try {
            cm.registerNetworkCallback(request, cb)
        } catch (e: Exception) {
            Log.w(TAG, "register failed: ${e.message}")
            return HomeReading(want, SsidState.UNKNOWN, null)
        }
        try {
            got.await(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        val name = HomeFlags.cleanSsid(raw.get())
        return HomeReading(want, if (name == null) SsidState.UNKNOWN else SsidState.KNOWN, name)
    }
}

// Reads the home network at the moment of a trip download, lets HomeFlags decide and logs the result.
class HomeSource(
    private val reader: () -> HomeReading,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    private val remember: (String, Long) -> Unit = { _, _ -> },
) {
    // The reading runs before the database transaction. Null context: the feature is off.
    fun context(ignitionOn: Boolean?): Pair<HomeContext?, HomeReading> {
        val r = runCatching(reader).getOrElse { HomeReading("", SsidState.UNKNOWN, null) }
        val now = clockMs()
        return (if (r.state == SsidState.OFF) null else HomeContext(now, r.onHome, ignitionOn)) to r
    }

    fun merge(dao: LogDao, receiver: String, incoming: List<Trip>, ignitionOn: Boolean?): Merged {
        val (ctx, reading) = context(ignitionOn)
        val marked = dao.mergeTrips(receiver, incoming, ctx)
        if (ctx != null) {
            val line = reading.logLine(marked.changed)
            log(line)
            remember(line, ctx.nowMs)
        }
        val retry = ctx != null && (reading.state == SsidState.NONE || reading.state == SsidState.UNKNOWN)
        return Merged(marked.trips.size, retry)
    }

    companion object {
        fun of(ctx: Context): HomeSource {
            val app = ctx.applicationContext
            return HomeSource(
                reader = { HomeNet.read(app) },
                log = { Log.i(HomeNet.TAG, it); AppLog.add(app, it) },
                remember = { line, ms -> HomeNet.remember(app, line, ms) },
            )
        }
    }
}
