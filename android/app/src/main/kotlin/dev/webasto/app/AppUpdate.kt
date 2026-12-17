package dev.webasto.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import webasto.protocol.FwVersion

// Update of the app itself from the GitHub release: webasto-app.apk, checked against SHA256SUMS-app of the same release
// (transfer errors only) and against the installed app (same package, newer version code, same signing certificate).
// Android refuses an APK with another signature anyway; the checks here give a clear message first.

class AppOffer(val version: String, val apkUrl: String, val sha256: String)

enum class AppFail { NETWORK, BAD_RELEASE, NO_APK, BAD_FILE, WRONG_PACKAGE, NOT_NEWER, SIGNATURE, NEED_PERMISSION, INSTALL }

class AppUpdateException(val kind: AppFail, message: String) : Exception(message)

// What the archive file and the installed app say about themselves.
class ApkInfo(val packageName: String, val versionCode: Long, val signers: Set<String>)

interface ApkInspector {
    fun archive(file: File): ApkInfo?
    fun installed(): ApkInfo
}

fun interface Download {
    // Streams a GET into the file. IOException for a network error, a status other than 200, a body above maxBytes or a
    // call that was cancelled. progress gets the bytes so far.
    fun to(url: String, file: File, maxBytes: Long, call: HttpCall, progress: (Long) -> Unit)
}

object UrlDownload : Download {
    override fun to(url: String, file: File, maxBytes: Long, call: HttpCall, progress: (Long) -> Unit) {
        if (!url.startsWith("https://")) throw IOException("no https")
        val c = URL(url).openConnection() as HttpURLConnection
        call.onCancel { c.disconnect() }
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "webasto-app")
            val code = c.responseCode
            if (code != 200) throw IOException("HTTP $code")
            var total = 0L
            c.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        if (call.cancelled) throw IOException("cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        total += n
                        if (total > maxBytes) throw IOException("too large")
                        progress(total)
                    }
                }
            }
        } finally {
            c.disconnect()
        }
    }
}

fun interface ApkInstaller {
    // Hands the verified file to the system installer, which asks the user; sha256 is checked again while the file is
    // copied into the session. NEED_PERMISSION when the app may not install.
    fun install(file: File, sha256: String)

    fun canInstall(): Boolean = true
}

object AppRelease {
    const val APK = "webasto-app.apk"
    const val SUMS = "SHA256SUMS-app"
    const val APK_MAX = 80L * 1024 * 1024

    // The hash of name in a sha256sum file ("<hex>  name" or "<hex> *name"), lower case; null when the line is missing or malformed.
    fun sumOf(text: String, name: String): String? {
        for (line in text.lineSequence()) {
            val m = Regex("^([0-9a-fA-F]{64}) [ *](.+)$").find(line.trim()) ?: continue
            if (m.groupValues[2] == name) return m.groupValues[1].lowercase()
        }
        return null
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { i ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

enum class AppRun { IDLE, CHECKING, DOWNLOADING, INSTALLING, FAILED }

// What the card in Info shows. latest is set once a newer release is known; needsPermission shows the button to the
// system page for "install unknown apps".
class AppUpdateState(
    val run: AppRun = AppRun.IDLE,
    val latest: String? = null,
    val message: Phrase? = null,
    val tone: Tone = Tone.NEUTRAL,
    val needsPermission: Boolean = false,
) {
    // INSTALLING is not busy: the system dialog can be lost (blocked, dismissed), so the user must be able to try again.
    val busy: Boolean get() = run == AppRun.CHECKING || run == AppRun.DOWNLOADING
    val cancellable: Boolean get() = busy
}

class AppUpdater(
    private val scope: CoroutineScope,
    private val http: Http,
    private val download: Download,
    private val inspector: ApkInspector,
    private val installer: ApkInstaller,
    private val cacheDir: File,
    private val installedVersion: String,
    private val latestUrl: String = OtaRelease.LATEST_URL,
    private val io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow(AppUpdateState())
    val state: StateFlow<AppUpdateState> get() = _state
    @Volatile private var job: Job? = null
    @Volatile private var offer: AppOffer? = null

    // The newest release with its APK and hash. Throws AppUpdateException.
    suspend fun latest(): AppOffer = withContext(io) {
        val release = try {
            OtaRelease.parseRelease(bytes(latestUrl, "application/vnd.github+json", OtaRelease.JSON_MAX, OtaRelease.JSON_DEADLINE_MS).toString(Charsets.UTF_8))
        } catch (e: OtaFetchException) {
            throw AppUpdateException(AppFail.BAD_RELEASE, e.message ?: "release")
        }
        val (tag, urls) = release
        val version = FwVersion.release(tag) ?: throw AppUpdateException(AppFail.BAD_RELEASE, "tag $tag")
        val apk = urls[AppRelease.APK] ?: throw AppUpdateException(AppFail.NO_APK, "no ${AppRelease.APK}")
        val sums = urls[AppRelease.SUMS] ?: throw AppUpdateException(AppFail.NO_APK, "no ${AppRelease.SUMS}")
        val sum = AppRelease.sumOf(bytes(sums, "application/octet-stream", 4096, OtaRelease.JSON_DEADLINE_MS).toString(Charsets.UTF_8), AppRelease.APK)
            ?: throw AppUpdateException(AppFail.BAD_RELEASE, "no hash of ${AppRelease.APK}")
        AppOffer(version, apk, sum)
    }

    // The APK of the offer in the cache, loaded and checked: hash of the release, same package, newer version code, same
    // signing certificate. A cached file is checked again. Throws AppUpdateException.
    suspend fun prepare(offer: AppOffer, progress: (Long) -> Unit = {}): File = withContext(io) {
        cacheDir.mkdirs()
        val file = File(cacheDir, "webasto-app-${offer.version}.apk")
        cacheDir.listFiles()?.filter { it != file }?.forEach { it.delete() }
        if (!file.isFile || AppRelease.sha256(file) != offer.sha256) {
            val call = HttpCall()
            try {
                coroutineScope {
                    val watch = launch { try { delay(DOWNLOAD_DEADLINE_MS) } finally { call.cancel() } }
                    try {
                        download.to(offer.apkUrl, file, AppRelease.APK_MAX, call, progress)
                    } finally {
                        watch.cancel()
                    }
                }
            } catch (e: IOException) {
                file.delete()
                currentCoroutineContext().ensureActive()
                throw AppUpdateException(AppFail.NETWORK, e.message ?: e.javaClass.simpleName)
            }
            if (AppRelease.sha256(file) != offer.sha256) {
                file.delete()
                throw AppUpdateException(AppFail.BAD_FILE, "sha256 mismatch")
            }
        }
        val have = inspector.installed()
        val info = inspector.archive(file) ?: run { file.delete(); throw AppUpdateException(AppFail.BAD_FILE, "not an APK") }
        fun reject(kind: AppFail, why: String): Nothing { file.delete(); throw AppUpdateException(kind, why) }
        if (info.packageName != have.packageName) reject(AppFail.WRONG_PACKAGE, info.packageName)
        if (info.versionCode <= have.versionCode) reject(AppFail.NOT_NEWER, "${info.versionCode} <= ${have.versionCode}")
        if (info.signers.isEmpty() || info.signers != have.signers) reject(AppFail.SIGNATURE, "certificate differs")
        file
    }

    private suspend fun bytes(url: String, accept: String, max: Int, deadlineMs: Long): ByteArray {
        val call = HttpCall()
        try {
            return coroutineScope {
                val watch = launch { try { delay(deadlineMs) } finally { call.cancel() } }
                try {
                    http.get(url, accept, max, call)
                } finally {
                    watch.cancel()
                }
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw AppUpdateException(AppFail.NETWORK, e.message ?: e.javaClass.simpleName)
        }
    }

    fun check() {
        if (_state.value.busy) return
        job = scope.launch {
            _state.value = AppUpdateState(AppRun.CHECKING, message = phrase(R.string.appupdate_checking))
            try {
                val o = latest()
                if (FwVersion.isUpdate(installedVersion, o.version)) {
                    offer = o
                    _state.value = AppUpdateState(AppRun.IDLE, o.version, message = phrase(R.string.appupdate_available, o.version))
                } else {
                    offer = null
                    _state.value = AppUpdateState(AppRun.IDLE, message = phrase(R.string.appupdate_current), tone = Tone.OK)
                }
            } catch (e: CancellationException) {
                _state.value = AppUpdateState(message = phrase(R.string.appupdate_cancelled))
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    // Loads the offered APK, checks it and opens the system installer.
    fun install() {
        val o = offer ?: return
        if (_state.value.busy) return
        if (!installer.canInstall()) { fail(AppUpdateException(AppFail.NEED_PERMISSION, "install unknown apps"), o.version); return }
        job = scope.launch {
            _state.value = AppUpdateState(AppRun.DOWNLOADING, o.version, message = phrase(R.string.appupdate_downloading, o.version))
            try {
                val file = prepare(o)
                _state.value = AppUpdateState(AppRun.INSTALLING, o.version, message = phrase(R.string.appupdate_installing))
                withContext(io) { installer.install(file, o.sha256) }
            } catch (e: CancellationException) {
                _state.value = AppUpdateState(latest = o.version, message = phrase(R.string.appupdate_cancelled))
                throw e
            } catch (e: Exception) {
                fail(e, o.version)
            }
        }
    }

    fun cancel() { job?.cancel() }

    // The result of the system installer (receiver): the user declined, or the install failed.
    fun installResult(ok: Boolean, text: String?) {
        if (ok) {
            _state.value = AppUpdateState(latest = offer?.version)
            return
        }
        log("app update: install ended: $text")
        _state.value = AppUpdateState(AppRun.FAILED, offer?.version, message = phrase(R.string.appupdate_err_install, text ?: "?"), tone = Tone.ERR)
    }

    private fun fail(e: Exception, latest: String? = null) {
        log("app update: ${e.javaClass.simpleName}: ${e.message}")
        val kind = (e as? AppUpdateException)?.kind
        val msg = e.message ?: ""
        val text = when (kind) {
            AppFail.NETWORK -> phrase(R.string.appupdate_err_network, msg)
            AppFail.BAD_RELEASE -> phrase(R.string.appupdate_err_release, msg)
            AppFail.NO_APK -> phrase(R.string.appupdate_err_no_apk)
            AppFail.BAD_FILE -> phrase(R.string.appupdate_err_file, msg)
            AppFail.WRONG_PACKAGE -> phrase(R.string.appupdate_err_package)
            AppFail.NOT_NEWER -> phrase(R.string.appupdate_err_not_newer)
            AppFail.SIGNATURE -> phrase(R.string.appupdate_err_signature)
            AppFail.NEED_PERMISSION -> phrase(R.string.appupdate_err_permission)
            AppFail.INSTALL, null -> phrase(R.string.appupdate_err_install, msg)
        }
        _state.value = AppUpdateState(AppRun.FAILED, latest ?: offer?.version, message = text, tone = Tone.ERR, needsPermission = kind == AppFail.NEED_PERMISSION)
    }

    companion object {
        const val DOWNLOAD_DEADLINE_MS = 300_000L

        @Volatile private var instance: AppUpdater? = null

        fun of(ctx: Context): AppUpdater = instance ?: synchronized(this) {
            instance ?: run {
                val app = ctx.applicationContext
                val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "0.0.0"
                AppUpdater(
                    CoroutineScope(SupervisorJob() + Dispatchers.Default), UrlHttp, UrlDownload, SystemApkInspector(app), SystemApkInstaller(app),
                    File(app.cacheDir, "appupdate"), version, log = { AppLog.add(app, it) },
                ).also { instance = it }
            }
        }
    }
}

class SystemApkInspector(private val ctx: Context) : ApkInspector {
    private val pm get() = ctx.packageManager

    private fun signers(info: android.content.pm.PackageInfo): Set<String> {
        val s = info.signingInfo ?: return emptySet()
        val list = if (s.hasMultipleSigners()) s.apkContentsSigners else s.signingCertificateHistory.takeLast(1).toTypedArray()
        val md = { b: ByteArray -> MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) } }
        return list.map { md(it.toByteArray()) }.toSet()
    }

    override fun archive(file: File): ApkInfo? {
        val i = pm.getPackageArchiveInfo(file.path, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())) ?: return null
        return ApkInfo(i.packageName ?: return null, i.longVersionCode, signers(i))
    }

    override fun installed(): ApkInfo {
        val i = pm.getPackageInfo(ctx.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        return ApkInfo(ctx.packageName, i.longVersionCode, signers(i))
    }
}

class SystemApkInstaller(private val ctx: Context) : ApkInstaller {
    override fun canInstall() = ctx.packageManager.canRequestPackageInstalls()

    override fun install(file: File, sha256: String) {
        if (!canInstall()) throw AppUpdateException(AppFail.NEED_PERMISSION, "install unknown apps")
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(ctx.packageName) }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { s ->
                val md = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    s.openWrite("app.apk", 0, file.length()).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            md.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                        s.fsync(out)
                    }
                }
                if (md.digest().joinToString("") { "%02x".format(it) } != sha256) throw AppUpdateException(AppFail.BAD_FILE, "sha256 changed before install")
                val result = Intent(ctx, InstallResultReceiver::class.java).setPackage(ctx.packageName)
                val pending = PendingIntent.getBroadcast(ctx, id, result, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                s.commit(pending.intentSender)
            }
        } catch (e: AppUpdateException) {
            installer.abandonSession(id)
            throw e
        } catch (e: Exception) {
            installer.abandonSession(id)
            throw AppUpdateException(AppFail.INSTALL, e.message ?: e.javaClass.simpleName)
        }
    }

    companion object {
        // The system page where the user allows this app to install apps.
        fun permissionIntent(ctx: Context): Intent =
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

// Result of the install session: the system asks the user first (STATUS_PENDING_USER_ACTION), then reports the end.
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                val started = confirm != null && runCatching { ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
                if (!started) AppUpdater.of(ctx).installResult(false, ctx.getString(R.string.appupdate_err_prompt))
            }
            PackageInstaller.STATUS_SUCCESS -> AppUpdater.of(ctx).installResult(true, null)
            PackageInstaller.STATUS_FAILURE_ABORTED -> AppUpdater.of(ctx).installResult(false, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ctx.getString(R.string.appupdate_aborted))
            else -> AppUpdater.of(ctx).installResult(false, "$status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()}".trim())
        }
    }
}
