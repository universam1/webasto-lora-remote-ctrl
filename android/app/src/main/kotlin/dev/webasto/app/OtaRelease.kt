package dev.webasto.app

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import webasto.protocol.FwVersion
import webasto.protocol.Ota

// The image of one role as the release publishes it: the raw .bin and its SHA-256 from SHA256SUMS.
class OtaEntry(val file: String, val sha256: String)

// The newest release: its version (without the v) and the images it lists. urls: asset name to download URL.
class OtaOffer(val version: String, val entries: Map<Int, OtaEntry>, val urls: Map<String, String>)

// wire is what the frames carry (the zlib stream of the image, made by the app); imageSize and sha256 describe the image.
class OtaImage(val version: String, val role: Int, val sha256: String, val imageSize: Long, val wire: ByteArray)

enum class OtaFetch { NETWORK, BAD_RELEASE, NO_PACKAGE, BAD_SUMS, NO_IMAGE, BAD_FILE }

class OtaFetchException(val kind: OtaFetch, message: String) : Exception(message)

interface OtaSource {
    suspend fun latest(): OtaOffer

    // The image of the role, cached or downloaded and checked against SHA256SUMS, with its zlib stream.
    suspend fun image(offer: OtaOffer, role: Int): OtaImage
}

// Lets the caller end a running request: cancel() runs the hook (disconnect) of the call, also one that comes later.
class HttpCall {
    @Volatile var cancelled = false
        private set
    @Volatile private var hook: (() -> Unit)? = null

    fun onCancel(h: () -> Unit) {
        hook = h
        if (cancelled) h()
    }

    fun cancel() {
        cancelled = true
        hook?.invoke()
    }
}

fun interface Http {
    // Body of a GET, redirects followed. IOException for a network error, a status other than 200, a body above maxBytes
    // or a call that was cancelled.
    fun get(url: String, accept: String, maxBytes: Int, call: HttpCall): ByteArray
}

object UrlHttp : Http {
    override fun get(url: String, accept: String, maxBytes: Int, call: HttpCall): ByteArray {
        if (!url.startsWith("https://")) throw IOException("no https")
        val c = URL(url).openConnection() as HttpURLConnection
        call.onCancel { c.disconnect() }
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 30_000
            c.setRequestProperty("Accept", accept)
            c.setRequestProperty("User-Agent", "webasto-app")
            val code = c.responseCode
            if (code != 200) throw IOException("HTTP $code")
            val out = java.io.ByteArrayOutputStream()
            c.inputStream.use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    if (call.cancelled) throw IOException("cancelled")
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes) throw IOException("too large")
                }
            }
            return out.toByteArray()
        } finally {
            c.disconnect()
        }
    }
}

object OtaRelease {
    const val LATEST_URL = "https://api.github.com/repos/universam1/webasto-lora-remote-ctrl/releases/latest"
    const val SUMS = "SHA256SUMS"
    const val JSON_MAX = 256 * 1024
    const val IMAGE_MAX = 4 * 1024 * 1024
    const val JSON_DEADLINE_MS = 30_000L
    const val IMAGE_DEADLINE_MS = 120_000L

    fun roleName(role: Int): String = when (role) {
        Ota.ROLE_SENDER -> "sender"
        Ota.ROLE_LIGHT -> "light"
        else -> "receiver"
    }

    // The asset of the role: the image as the build makes it.
    fun fileName(role: Int): String = roleName(role) + ".bin"

    // The zlib stream (RFC 1950, level 9, 32 KB window) that OtaStart announces with the zlib flag. check runs between
    // the blocks, so a cancel ends it.
    fun compress(raw: ByteArray, check: () -> Unit = {}): ByteArray {
        val d = java.util.zip.Deflater(9)
        try {
            d.setInput(raw)
            d.finish()
            val out = java.io.ByteArrayOutputStream(raw.size / 2 + 1024)
            val buf = ByteArray(16 * 1024)
            while (!d.finished()) {
                check()
                out.write(buf, 0, d.deflate(buf))
            }
            return out.toByteArray()
        } finally {
            d.end()
        }
    }

    // tag_name and the assets by name. Throws BAD_RELEASE.
    fun parseRelease(json: String): Pair<String, Map<String, String>> {
        try {
            val o = JSONObject(json)
            val tag = o.getString("tag_name")
            val assets = o.optJSONArray("assets")
            val urls = HashMap<String, String>()
            if (assets != null) for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                urls[a.getString("name")] = a.getString("browser_download_url")
            }
            return tag to urls
        } catch (e: org.json.JSONException) {
            throw OtaFetchException(OtaFetch.BAD_RELEASE, e.message ?: "json")
        }
    }

    fun sha256(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    fun fromHex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}

// GitHub releases/latest (no token), then SHA256SUMS, then the .bin of the role. The raw images are cached in cacheDir
// by version and role and checked again before every use; the zlib stream is made from them on every call.
class GithubOtaSource(
    private val cacheDir: File,
    private val http: Http = UrlHttp,
    private val latestUrl: String = OtaRelease.LATEST_URL,
    private val io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val jsonDeadlineMs: Long = OtaRelease.JSON_DEADLINE_MS,
    private val imageDeadlineMs: Long = OtaRelease.IMAGE_DEADLINE_MS,
) : OtaSource {
    override suspend fun latest(): OtaOffer = withContext(io) {
        val (tag, urls) = OtaRelease.parseRelease(text(latestUrl, "application/vnd.github+json"))
        val version = FwVersion.release(tag) ?: throw OtaFetchException(OtaFetch.BAD_RELEASE, "tag $tag")
        val sumsUrl = urls[OtaRelease.SUMS] ?: throw OtaFetchException(OtaFetch.NO_PACKAGE, "no ${OtaRelease.SUMS}")
        val sums = text(sumsUrl, "application/octet-stream")
        val entries = HashMap<Int, OtaEntry>()
        for (role in listOf(Ota.ROLE_RECEIVER, Ota.ROLE_SENDER, Ota.ROLE_LIGHT)) {
            val file = OtaRelease.fileName(role)
            if (urls[file] == null) continue
            val sum = AppRelease.sumOf(sums, file) ?: throw OtaFetchException(OtaFetch.BAD_SUMS, "no hash of $file")
            entries[role] = OtaEntry(file, sum)
        }
        if (entries.isEmpty()) throw OtaFetchException(OtaFetch.NO_PACKAGE, "no firmware image in the release")
        OtaOffer(version, entries, urls)
    }

    override suspend fun image(offer: OtaOffer, role: Int): OtaImage = withContext(io) {
        val entry = offer.entries[role] ?: throw OtaFetchException(OtaFetch.NO_IMAGE, "no ${OtaRelease.roleName(role)} entry")
        val file = File(cacheDir, "${offer.version}-${OtaRelease.roleName(role)}.bin")
        val raw = cached(file, entry) ?: run {
            val url = offer.urls[entry.file] ?: throw OtaFetchException(OtaFetch.NO_IMAGE, "no asset ${entry.file}")
            val data = get(url, "application/octet-stream", OtaRelease.IMAGE_MAX + 1, imageDeadlineMs)
            check(data, entry)
            runCatching {
                cacheDir.mkdirs()
                cacheDir.listFiles()?.filter { it.name.endsWith(".z") || it.name.endsWith(".bin") || it.name.endsWith(".part") }?.forEach { it.delete() }
                val part = File(cacheDir, file.name + ".part")
                part.writeBytes(data)
                if (!part.renameTo(file)) part.delete()
            }
            data
        }
        val ctx = currentCoroutineContext()
        OtaImage(offer.version, role, entry.sha256, raw.size.toLong(), OtaRelease.compress(raw) { ctx.ensureActive() })
    }

    private fun cached(file: File, entry: OtaEntry): ByteArray? {
        if (!file.isFile || file.length() !in 1..OtaRelease.IMAGE_MAX.toLong()) return null
        val data = runCatching { file.readBytes() }.getOrNull() ?: return null
        return data.takeIf { OtaRelease.sha256(it) == entry.sha256 } ?: run { file.delete(); null }
    }

    private fun check(data: ByteArray, entry: OtaEntry) {
        if (data.isEmpty() || data.size > OtaRelease.IMAGE_MAX) throw OtaFetchException(OtaFetch.BAD_FILE, "size ${data.size}")
        if (OtaRelease.sha256(data) != entry.sha256) throw OtaFetchException(OtaFetch.BAD_FILE, "sha256 mismatch")
        if (data[0] != 0xE9.toByte()) throw OtaFetchException(OtaFetch.BAD_FILE, "not an ESP32 app image")
    }

    private suspend fun text(url: String, accept: String): String = String(get(url, accept, OtaRelease.JSON_MAX, jsonDeadlineMs), Charsets.UTF_8)

    // One request with a total deadline. Cancelling the caller or the deadline disconnects the blocked read.
    private suspend fun get(url: String, accept: String, maxBytes: Int, deadlineMs: Long): ByteArray {
        val call = HttpCall()
        try {
            return withTimeoutOrNull(deadlineMs) {
                withContext(io) {
                    // UNDISPATCHED: the watcher must be inside its try before a cancel can reach it, else the finally never runs.
                    val watch = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
                    try {
                        http.get(url, accept, maxBytes, call)
                    } finally {
                        watch.cancel()
                    }
                }
            } ?: throw OtaFetchException(OtaFetch.NETWORK, "timeout")
        } catch (e: IOException) {
            // The disconnect after a cancel shows up as an IOException; the cancel wins.
            currentCoroutineContext().ensureActive()
            throw OtaFetchException(OtaFetch.NETWORK, e.message ?: e.javaClass.simpleName)
        }
    }
}
