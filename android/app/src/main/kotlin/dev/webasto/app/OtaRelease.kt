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

// The image of one role as the release publishes it (ota-manifest.json): the zlib file and the decompressed image.
class OtaEntry(val file: String, val wireSize: Long, val imageSize: Long, val sha256: String, val zsha256: String)

// The newest release: its version (without the v) and what the manifest lists. urls: asset name to download URL.
class OtaOffer(val version: String, val entries: Map<Int, OtaEntry>, val urls: Map<String, String>)

class OtaImage(val version: String, val role: Int, val entry: OtaEntry, val wire: ByteArray)

enum class OtaFetch { NETWORK, BAD_RELEASE, NO_PACKAGE, BAD_MANIFEST, NO_IMAGE, BAD_FILE }

class OtaFetchException(val kind: OtaFetch, message: String) : Exception(message)

interface OtaSource {
    suspend fun latest(): OtaOffer

    // The cached or downloaded wire file of the role, checked against the manifest (size and zsha256).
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
    const val MANIFEST = "ota-manifest.json"
    const val JSON_MAX = 256 * 1024
    const val IMAGE_MAX = 4 * 1024 * 1024
    const val JSON_DEADLINE_MS = 30_000L
    const val IMAGE_DEADLINE_MS = 120_000L

    fun roleName(role: Int): String = if (role == Ota.ROLE_SENDER) "sender" else "receiver"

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

    // The manifest of the release: version and one entry per role that it lists. Throws BAD_MANIFEST.
    fun parseManifest(json: String): Pair<String, Map<Int, OtaEntry>> {
        try {
            val o = JSONObject(json)
            val entries = HashMap<Int, OtaEntry>()
            for ((role, name) in listOf(Ota.ROLE_RECEIVER to "receiver", Ota.ROLE_SENDER to "sender")) {
                val e = o.optJSONObject(name) ?: continue
                val entry = OtaEntry(
                    e.getString("file"), e.getLong("wireSize"), e.getLong("imageSize"),
                    e.getString("sha256").lowercase(), e.getString("zsha256").lowercase(),
                )
                if (entry.wireSize !in 1..IMAGE_MAX || entry.imageSize !in 1..0xFFFFFFFFL || !isHex(entry.sha256) || !isHex(entry.zsha256) ||
                    entry.file != "$name.bin.z"
                ) throw OtaFetchException(OtaFetch.BAD_MANIFEST, "$name entry invalid")
                entries[role] = entry
            }
            return o.getString("version") to entries
        } catch (e: org.json.JSONException) {
            throw OtaFetchException(OtaFetch.BAD_MANIFEST, e.message ?: "json")
        }
    }

    private fun isHex(s: String) = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }

    fun sha256(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    fun fromHex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}

// GitHub releases/latest (no token), then ota-manifest.json, then the .z of the role. The files are cached in cacheDir
// by version and role and checked again before every use.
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
        val manifestUrl = urls[OtaRelease.MANIFEST] ?: throw OtaFetchException(OtaFetch.NO_PACKAGE, "no ${OtaRelease.MANIFEST}")
        val (mv, entries) = OtaRelease.parseManifest(text(manifestUrl, "application/octet-stream"))
        if (FwVersion.release(mv) != version) throw OtaFetchException(OtaFetch.BAD_MANIFEST, "version $mv for $tag")
        OtaOffer(version, entries, urls)
    }

    override suspend fun image(offer: OtaOffer, role: Int): OtaImage = withContext(io) {
        val entry = offer.entries[role] ?: throw OtaFetchException(OtaFetch.NO_IMAGE, "no ${OtaRelease.roleName(role)} entry")
        val file = File(cacheDir, "${offer.version}-${OtaRelease.roleName(role)}.z")
        cached(file, entry)?.let { return@withContext OtaImage(offer.version, role, entry, it) }
        val url = offer.urls[entry.file] ?: throw OtaFetchException(OtaFetch.NO_IMAGE, "no asset ${entry.file}")
        val data = get(url, "application/octet-stream", (entry.wireSize + 1).toInt(), imageDeadlineMs)
        check(data, entry)
        runCatching {
            cacheDir.mkdirs()
            cacheDir.listFiles()?.filter { it.name.endsWith(".z") || it.name.endsWith(".part") }?.forEach { it.delete() }
            val part = File(cacheDir, file.name + ".part")
            part.writeBytes(data)
            if (!part.renameTo(file)) part.delete()
        }
        OtaImage(offer.version, role, entry, data)
    }

    private fun cached(file: File, entry: OtaEntry): ByteArray? {
        if (!file.isFile || file.length() != entry.wireSize) return null
        val data = runCatching { file.readBytes() }.getOrNull() ?: return null
        return data.takeIf { OtaRelease.sha256(it) == entry.zsha256 } ?: run { file.delete(); null }
    }

    private fun check(data: ByteArray, entry: OtaEntry) {
        if (data.size.toLong() != entry.wireSize) throw OtaFetchException(OtaFetch.BAD_FILE, "size ${data.size} of ${entry.wireSize}")
        if (OtaRelease.sha256(data) != entry.zsha256) throw OtaFetchException(OtaFetch.BAD_FILE, "zsha256 mismatch")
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
