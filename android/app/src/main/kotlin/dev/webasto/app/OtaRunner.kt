package dev.webasto.app

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import webasto.protocol.BulkFailure
import webasto.protocol.CmdResult
import webasto.protocol.FwVersion
import webasto.protocol.Ota
import webasto.protocol.Phase
import webasto.protocol.Status

enum class OtaRun { IDLE, CHECKING, DOWNLOADING, STARTING, SENDING, FINISHING, RESTARTING, DONE, FAILED }

// What the Firmware page shows. latest is the version of the newest release once it is known. sent and total count
// the wire bytes. message is the last result or hint, tone says how to show it.
class OtaState(
    val run: OtaRun = OtaRun.IDLE,
    val latest: String? = null,
    val sent: Long = 0,
    val total: Long = 0,
    val message: Phrase? = null,
    val tone: Tone = Tone.NEUTRAL,
    // Why a run ended without an update, as a short token for the adb test (OtaTest.kt); null while it runs or after a success.
    val kind: String? = null,
) {
    // A run owns the link (the hold, the screen stays on).
    val active: Boolean get() = run != OtaRun.IDLE && run != OtaRun.DONE && run != OtaRun.FAILED
    val busyWithRelease: Boolean get() = run == OtaRun.CHECKING || run == OtaRun.DOWNLOADING

    // Cancel works until the device is asked to finish: after that the image is checked and installed.
    val cancellable: Boolean get() = run == OtaRun.DOWNLOADING || run == OtaRun.STARTING || run == OtaRun.SENDING
}

// Heater, ventilation or run-on active, or the climate controller on: the device refuses an OTA then (Busy).
fun heaterRunning(s: Status?): Boolean = s != null && (s.phase == Phase.HEATING || s.phase == Phase.RUN_ON || s.phase == Phase.VENTILATING || s.climateActive)

// Update over Bluetooth: look up the newest release, load the file of the unit's role, send it with OtaStart, the bulk
// frames and OtaFinish, then wait for the unit to come back with the new version. One run at a time per process, so a
// run survives a tab change. The link hold comes from the caller (session, release).
class OtaRunner(
    private val scope: CoroutineScope,
    private val source: OtaSource,
    private val reconnectMs: Long = RECONNECT_MS,
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow(OtaState())
    val state: StateFlow<OtaState> get() = _state
    private var job: Job? = null

    // Looks up the newest release and says whether it is newer than the installed version.
    @Synchronized
    fun check(installed: String?, infoRole: Int?): Boolean {
        if (job?.isActive == true) return false
        _state.value = OtaState(OtaRun.CHECKING, _state.value.latest, message = phrase(R.string.ota_checking))
        job = scope.launch {
            try {
                val o = source.latest()
                val role = infoRole?.let(Ota::roleOf)
                _state.value = when {
                    role != null && o.entries[role] == null -> OtaState(OtaRun.IDLE, o.version, message = phrase(R.string.ota_err_no_image), tone = Tone.ERR)
                    FwVersion.isUpdate(installed, o.version) -> OtaState(OtaRun.IDLE, o.version, message = phrase(R.string.ota_available, o.version))
                    else -> OtaState(OtaRun.IDLE, o.version, message = phrase(R.string.ota_current), tone = Tone.OK)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("OTA check failed: ${e.javaClass.simpleName} ${e.message}")
                _state.value = OtaState(OtaRun.IDLE, _state.value.latest, message = fetchPhrase(e), tone = Tone.ERR)
            }
        }
        return true
    }

    // session returns the connected session with the link held, or null; release runs when the run ends in any way.
    @Synchronized
    fun install(installed: String?, infoRole: Int?, release: () -> Unit = {}, source: OtaSource = this.source, session: suspend () -> DeviceSession?): Boolean {
        if (job?.isActive == true) return false
        _state.value = OtaState(OtaRun.DOWNLOADING, _state.value.latest, message = phrase(R.string.ota_checking))
        job = scope.launch {
            try {
                run(installed, infoRole, source, session)
            } catch (e: CancellationException) {
                _state.value = OtaState(OtaRun.IDLE, _state.value.latest, message = phrase(R.string.ota_cancelled), kind = "cancelled")
                throw e
            } catch (e: Exception) {
                log("OTA failed: ${e.javaClass.simpleName} ${e.message}")
                fail(phrase(R.string.ota_err_other, e.message ?: e.javaClass.simpleName), "exception")
            } finally {
                runCatching(release)
            }
        }
        return true
    }

    // Only while the image is being loaded or sent; after OtaFinish the device decides.
    @Synchronized
    fun cancel() {
        if (_state.value.cancellable) job?.cancel()
    }

    private fun fail(message: Phrase, kind: String) {
        _state.update { OtaState(OtaRun.FAILED, it.latest, it.sent, it.total, message, Tone.ERR, kind) }
    }

    private suspend fun run(installed: String?, infoRole: Int?, source: OtaSource, session: suspend () -> DeviceSession?) {
        val role = infoRole?.let(Ota::roleOf) ?: return fail(phrase(R.string.ota_err_role), "no-role")
        // Always the manifest of now: an offer from an earlier check may be older than the newest release.
        val o = try {
            source.latest()
        } catch (e: OtaFetchException) {
            return fail(fetchPhrase(e), fetchKind(e))
        }
        _state.update { OtaState(OtaRun.DOWNLOADING, o.version, message = phrase(R.string.ota_downloading, o.version)) }
        if (!FwVersion.isUpdate(installed, o.version)) return _state.update { OtaState(OtaRun.IDLE, o.version, message = phrase(R.string.ota_current), tone = Tone.OK, kind = "not-newer") }
        val image = try {
            source.image(o, role)
        } catch (e: OtaFetchException) {
            return fail(fetchPhrase(e), fetchKind(e))
        }
        val s = session()
        if (s == null || s.state.value !is ConnState.Ready) return fail(phrase(R.string.ota_err_not_connected), "no-session")
        val info = s.info.value
        if (info?.role?.let(Ota::roleOf) != role) return fail(phrase(R.string.ota_err_wrong_unit), "wrong-unit")
        // The unit the link belongs to now, not the one shown at the tap.
        if (!FwVersion.isUpdate(info?.fw, o.version)) return _state.update { OtaState(OtaRun.IDLE, o.version, message = phrase(R.string.ota_current), tone = Tone.OK, kind = "not-newer") }
        if (heaterRunning(s.status.value?.status)) return fail(phrase(R.string.ota_heater), "heater")
        val entry = image.entry
        val req = OtaRequest(role, image.wire, entry.imageSize, OtaRelease.fromHex(entry.sha256))
        val total = image.wire.size.toLong()
        _state.value = OtaState(OtaRun.STARTING, o.version, 0, total, phrase(R.string.ota_starting))
        val before = s.info.value
        val res = s.ota(
            req,
            onPhase = { if (it == OtaPhase.FINISHING) _state.update { st -> OtaState(OtaRun.FINISHING, st.latest, total, total, phrase(R.string.ota_finishing)) } },
            onProgress = { n -> _state.update { st -> if (st.run == OtaRun.FINISHING) st else OtaState(OtaRun.SENDING, st.latest, n.toLong(), total, phrase(R.string.ota_sending, n / 1000, total / 1000)) } },
        )
        log("OTA result ok=${res.ok} stage=${res.stage} failure=${res.failure} code=${res.code} unconfirmed=${res.unconfirmed}")
        if (!res.ok && !res.unconfirmed) return fail(failurePhrase(res), failureKind(res))
        _state.value = OtaState(OtaRun.RESTARTING, o.version, total, total, phrase(R.string.ota_restarting))
        // The unit restarts and the link drops; the session reconnects, with the retry turned on in case the hold had it off.
        s.start(retry = true)
        val back = withTimeoutOrNull(reconnectMs) {
            combine(s.state, s.info) { st, i -> st is ConnState.Ready && i !== before }.first { it }
        }
        if (back == null) return fail(phrase(R.string.ota_err_no_return), "no-return")
        val now = s.info.value?.fw
        if (FwVersion.release(now) == o.version) {
            _state.value = OtaState(OtaRun.DONE, o.version, total, total, phrase(R.string.ota_done, o.version), Tone.OK)
        } else {
            fail(phrase(R.string.ota_err_version, now ?: "?", o.version), "version")
        }
    }

    companion object {
        const val RECONNECT_MS = 90_000L

        @Volatile private var instance: OtaRunner? = null

        fun of(ctx: Context): OtaRunner = instance ?: synchronized(this) {
            instance ?: run {
                val app = ctx.applicationContext
                OtaRunner(CoroutineScope(SupervisorJob() + Dispatchers.Default), GithubOtaSource(java.io.File(app.cacheDir, "ota")), log = { AppLog.add(app, it) })
                    .also { instance = it }
            }
        }

        fun fetchPhrase(e: Throwable): Phrase {
            val why = e.message ?: e.javaClass.simpleName
            val kind = (e as? OtaFetchException)?.kind ?: OtaFetch.NETWORK
            return when (kind) {
                OtaFetch.NETWORK -> phrase(R.string.ota_err_network, why)
                OtaFetch.BAD_RELEASE -> phrase(R.string.ota_err_release, why)
                OtaFetch.NO_PACKAGE -> phrase(R.string.ota_err_no_package)
                OtaFetch.BAD_MANIFEST -> phrase(R.string.ota_err_manifest, why)
                OtaFetch.NO_IMAGE -> phrase(R.string.ota_err_no_image)
                OtaFetch.BAD_FILE -> phrase(R.string.ota_err_file, why)
            }
        }

        fun fetchKind(e: Throwable): String = ((e as? OtaFetchException)?.kind ?: OtaFetch.NETWORK).name.lowercase().replace('_', '-')

        // stage and cause of a failed transfer, like "finish-unsupported" for a hash mismatch.
        fun failureKind(r: OtaResult): String {
            val cause = when {
                r.code == CmdResult.BUSY || r.failure == BulkFailure.BUSY -> "busy"
                r.code == CmdResult.LOW_MEMORY -> "lowmem"
                r.code == CmdResult.UNSUPPORTED || r.failure == BulkFailure.UNSUPPORTED -> "unsupported"
                r.code == CmdResult.TIMEOUT || r.failure == BulkFailure.TIMEOUT -> "timeout"
                else -> r.failure?.name?.lowercase()?.replace('_', '-') ?: "other"
            }
            return r.stage.name.lowercase() + "-" + cause
        }

        fun failurePhrase(r: OtaResult): Phrase = when {
            r.code == CmdResult.BUSY || r.failure == BulkFailure.BUSY -> phrase(R.string.ota_err_busy)
            r.code == CmdResult.LOW_MEMORY -> phrase(R.string.ota_err_memory)
            r.code == CmdResult.UNSUPPORTED || r.failure == BulkFailure.UNSUPPORTED ->
                phrase(if (r.stage == OtaStage.START) R.string.ota_err_refused else R.string.ota_err_image)
            r.code == CmdResult.TIMEOUT || r.failure == BulkFailure.TIMEOUT -> phrase(R.string.ota_err_timeout)
            r.failure == BulkFailure.DISCONNECTED || r.failure == BulkFailure.NOT_CONNECTED -> phrase(R.string.ota_err_link)
            r.failure == BulkFailure.CRC -> phrase(R.string.ota_err_crc)
            else -> phrase(R.string.ota_err_other, r.detail ?: r.failure?.name ?: "?")
        }
    }
}
