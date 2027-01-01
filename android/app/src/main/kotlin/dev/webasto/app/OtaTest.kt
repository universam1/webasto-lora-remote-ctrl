package dev.webasto.app

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// The release files of the adb test: a directory with version.txt (the version as a tag or number) and receiver.bin
// sender.bin and/or light.bin as the build makes them. Same checks and the same compression as GithubOtaSource, no network.
// badHash sends a wrong sha256 of the image in OtaStart, so the unit has to refuse at Finish.
class LocalOtaSource(private val dir: File, private val badHash: Boolean = false) : OtaSource {
    override suspend fun latest(): OtaOffer = withContext(Dispatchers.IO) {
        val f = File(dir, "version.txt")
        if (!f.isFile) throw OtaFetchException(OtaFetch.NO_PACKAGE, "no version.txt in ${dir.name}")
        val text = try {
            String(f.readBytes(), Charsets.UTF_8).trim()
        } catch (e: IOException) {
            throw OtaFetchException(OtaFetch.NO_PACKAGE, e.message ?: "read")
        }
        val version = webasto.protocol.FwVersion.release(text) ?: throw OtaFetchException(OtaFetch.BAD_RELEASE, "version $text")
        val entries = HashMap<Int, OtaEntry>()
        for (role in listOf(webasto.protocol.Ota.ROLE_RECEIVER, webasto.protocol.Ota.ROLE_SENDER, webasto.protocol.Ota.ROLE_LIGHT)) {
            val file = OtaRelease.fileName(role)
            val img = File(dir, file)
            if (img.isFile) entries[role] = OtaEntry(file, OtaRelease.sha256(read(img)))
        }
        if (entries.isEmpty()) throw OtaFetchException(OtaFetch.NO_PACKAGE, "no image in ${dir.name}")
        OtaOffer(version, entries, emptyMap())
    }

    override suspend fun image(offer: OtaOffer, role: Int): OtaImage = withContext(Dispatchers.IO) {
        val entry = offer.entries[role] ?: throw OtaFetchException(OtaFetch.NO_IMAGE, "no ${OtaRelease.roleName(role)} entry")
        val f = File(dir, entry.file)
        if (!f.isFile) throw OtaFetchException(OtaFetch.NO_IMAGE, "no file ${entry.file}")
        val data = read(f)
        if (data.isEmpty() || data.size > OtaRelease.IMAGE_MAX) throw OtaFetchException(OtaFetch.BAD_FILE, "size ${data.size}")
        if (OtaRelease.sha256(data) != entry.sha256) throw OtaFetchException(OtaFetch.BAD_FILE, "sha256 mismatch")
        if (data[0] != 0xE9.toByte()) throw OtaFetchException(OtaFetch.BAD_FILE, "not an ESP32 app image")
        val ctx = kotlin.coroutines.coroutineContext
        val sha = if (badHash) flipFirst(entry.sha256) else entry.sha256
        OtaImage(offer.version, role, sha, data.size.toLong(), OtaRelease.compress(data) { ctx.ensureActive() })
    }

    private fun read(f: File): ByteArray = try {
        f.readBytes()
    } catch (e: IOException) {
        throw OtaFetchException(OtaFetch.BAD_FILE, e.message ?: "read")
    }

    private fun flipFirst(hex: String) = (if (hex[0] == '0') "1" else "0") + hex.substring(1)
}

// The directory of the request below the app's files dir (reachable with run-as), or null when it leaves it.
internal fun otaTestDir(filesDir: File, name: String): File? {
    val root = filesDir.canonicalFile
    val f = (if (name.startsWith("/")) File(name) else File(root, name)).canonicalFile
    return f.takeIf { it != root && it.path.startsWith(root.path + File.separator) && it.isDirectory }
}

class OtaTestRequest(val dir: String, val cancelAt: Int?, val badHash: Boolean)

// adb shell am start -n dev.webasto.app/.MainActivity --es otatest <dir> [--ei otacancelat <percent>] [--ez otabadhash true].
// Debug builds only, like the bulk test: the activity is exported.
internal fun otaTestRequest(debuggable: Boolean, dir: String?, cancelAt: Int?, badHash: Boolean): OtaTestRequest? =
    if (debuggable && !dir.isNullOrBlank()) OtaTestRequest(dir, cancelAt?.takeIf { it in 1..99 }, badHash) else null

// Runs the install flow of the Firmware page with a local source and reports every phase as one line: the same
// OtaRunner, so the checks, the hold and the cancel are those of the button. One run at a time.
class OtaTestDriver(
    private val scope: CoroutineScope,
    private val runner: OtaRunner,
    private val begin: () -> Unit,
    private val out: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var job: Job? = null

    // session returns the connected session with the link held, or null; release gives the hold back (also when it
    // returns null). False while a run is going.
    @Synchronized
    fun start(source: OtaSource, cancelAt: Int?, release: () -> Unit, session: suspend () -> DeviceSession?): Boolean {
        if (job?.isActive == true) return false
        job = scope.launch { run(source, cancelAt, release, session) }
        return true
    }

    fun reject(kind: String) {
        begin()
        out("OTATEST result=error kind=$kind bytes=0 ms=0 kbps=0.0 version=-")
    }

    private suspend fun run(source: OtaSource, cancelAt: Int?, release: () -> Unit, session: suspend () -> DeviceSession?) {
        begin()
        val t0 = now()
        fun ms() = now() - t0
        val s = try {
            session()
        } catch (e: kotlinx.coroutines.CancellationException) {
            runCatching(release)
            throw e
        }
        val info = s?.let { withTimeoutOrNull(INFO_WAIT_MS) { it.info.first { i -> i != null } } }
        if (s == null || info == null) {
            runCatching(release)
            out("OTATEST result=error kind=no-session bytes=0 ms=${ms()} kbps=0.0 version=-")
            return
        }
        val t1 = now()
        fun ms1() = now() - t1
        out("OTATEST phase=check installed=${info.fw} role=${info.role}")
        if (!runner.install(info.fw, info.role, release, source) { s }) {
            runCatching(release)
            out("OTATEST result=error kind=busy bytes=0 ms=${ms1()} kbps=0.0 version=${s.info.value?.fw ?: "-"}")
            return
        }
        var checked = false
        var started = false
        var finished = false
        var cancelled = false
        var nextPct = 10
        var streamAt = t1
        var streamEnd = 0L
        var last = runner.state.value
        runner.state.transformWhile { st -> emit(st); !terminal(st) }.collect { st ->
            last = st
            when (st.run) {
                OtaRun.DOWNLOADING -> if (!checked && st.message.resId() == R.string.ota_downloading) {
                    checked = true
                    out("OTATEST phase=check version=${st.latest} installed=${info.fw} ms=${ms1()}")
                }
                OtaRun.STARTING -> if (!started) {
                    started = true
                    streamAt = now()
                    out("OTATEST phase=start bytes=${st.total} ms=${ms1()}")
                }
                OtaRun.SENDING -> {
                    val pct = if (st.total > 0) (st.sent * 100 / st.total).toInt() else 0
                    while (nextPct <= 100 && pct >= nextPct) {
                        out("OTATEST phase=stream pct=$nextPct sent=${st.sent} ms=${ms1()}")
                        nextPct += 10
                    }
                    if (cancelAt != null && !cancelled && pct >= cancelAt) {
                        cancelled = true
                        runner.cancel()
                    }
                }
                OtaRun.FINISHING -> if (!finished) {
                    finished = true
                    streamEnd = now()
                    out("OTATEST phase=finish sent=${st.sent} ms=${ms1()}")
                }
                OtaRun.RESTARTING -> out("OTATEST phase=reconnect state=wait ms=${ms1()}")
                else -> {}
            }
        }
        val total = last.total
        val end = if (streamEnd != 0L) streamEnd else now()
        val kbps = if (end > streamAt) last.sent.toDouble() / (end - streamAt) else 0.0
        val fw = s.info.value?.fw ?: "-"
        if (last.run == OtaRun.DONE) {
            out("OTATEST phase=reconnect state=back ms=${ms1()}")
            out("OTATEST result=ok kind=done bytes=$total ms=${ms1()} kbps=${fmt(kbps)} version=$fw")
        } else {
            out("OTATEST result=error kind=${last.kind ?: "unknown"} bytes=$total ms=${ms1()} kbps=${fmt(kbps)} version=$fw")
        }
    }

    private fun terminal(st: OtaState) = st.run == OtaRun.DONE || st.run == OtaRun.FAILED || (st.run == OtaRun.IDLE && st.kind != null)

    private fun fmt(v: Double) = String.format(Locale.ROOT, "%.1f", v)

    private fun Phrase?.resId(): Int? = (this as? Phrase.Res)?.id

    companion object {
        private const val TAG = "OtaTest"
        const val SESSION_WAIT_MS = 60_000L
        private const val INFO_WAIT_MS = 5_000L

        @Volatile private var instance: OtaTestDriver? = null

        // Logcat tag OtaTest and files/otatest.txt, which holds the lines of the newest run.
        fun of(ctx: Context): OtaTestDriver = instance ?: synchronized(this) {
            instance ?: run {
                val app = ctx.applicationContext
                val file = File(app.filesDir, "otatest.txt")
                OtaTestDriver(
                    CoroutineScope(SupervisorJob() + Dispatchers.Default),
                    OtaRunner.of(app),
                    begin = { runCatching { file.writeText("") } },
                    out = { line ->
                        Log.i(TAG, line)
                        runCatching { file.appendText(line + "\n") }
                    },
                ).also { instance = it }
            }
        }
    }
}
