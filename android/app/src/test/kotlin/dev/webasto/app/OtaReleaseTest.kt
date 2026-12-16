package dev.webasto.app

import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import webasto.protocol.Ota

@OptIn(ExperimentalCoroutinesApi::class)
class OtaReleaseTest {
    private val image = testImage(5000)
    private val wire = zlib(image)

    private fun manifest(version: String = "2.24.0", zsha: String = OtaRelease.sha256(wire), wireSize: Int = wire.size, sender: Boolean = false) = """
        {"version":"$version",
         "receiver":{"file":"receiver.bin.z","wireSize":$wireSize,"imageSize":${image.size},"sha256":"${OtaRelease.sha256(image)}","zsha256":"$zsha"}
         ${if (sender) ""","sender":{"file":"sender.bin.z","wireSize":$wireSize,"imageSize":${image.size},"sha256":"${OtaRelease.sha256(image)}","zsha256":"$zsha"}""" else ""}
        }
    """.trimIndent()

    private fun release(tag: String = "v2.24.0", withManifest: Boolean = true): String {
        val assets = mutableListOf(
            """{"name":"receiver.bin.z","browser_download_url":"https://example.org/dl/receiver.bin.z","size":1}""",
            """{"name":"sender.bin.z","browser_download_url":"https://example.org/dl/sender.bin.z","size":1}""",
        )
        if (withManifest) assets.add("""{"name":"ota-manifest.json","browser_download_url":"https://example.org/dl/ota-manifest.json"}""")
        return """{"tag_name":"$tag","name":"x","draft":false,"assets":[${assets.joinToString(",")}]}"""
    }

    private class FakeHttp(val files: MutableMap<String, ByteArray>) : Http {
        val calls = mutableListOf<String>()
        val limits = mutableMapOf<String, Int>()
        override fun get(url: String, accept: String, maxBytes: Int, call: HttpCall): ByteArray {
            calls.add(url)
            limits[url] = maxBytes
            val b = files[url] ?: throw IOException("HTTP 404")
            if (b.size > maxBytes) throw IOException("too large")
            return b
        }
    }

    // Blocks like a stalled socket until the call is cancelled.
    private class StalledHttp(val inner: Http, val stallUrl: String) : Http {
        val started = java.util.concurrent.CountDownLatch(1)
        val cancelled = java.util.concurrent.CountDownLatch(1)
        override fun get(url: String, accept: String, maxBytes: Int, call: HttpCall): ByteArray {
            if (url != stallUrl) return inner.get(url, accept, maxBytes, call)
            call.onCancel { cancelled.countDown() }
            started.countDown()
            cancelled.await()
            throw IOException("cancelled")
        }
    }

    private val latestUrl = "https://api.example.org/releases/latest"
    private val dir = java.nio.file.Files.createTempDirectory("ota-test").toFile().also { it.deleteOnExit() }

    private fun files(rel: String = release(), man: String = manifest(), z: ByteArray = wire) = mutableMapOf(
        latestUrl to rel.toByteArray(),
        "https://example.org/dl/ota-manifest.json" to man.toByteArray(),
        "https://example.org/dl/receiver.bin.z" to z,
        "https://example.org/dl/sender.bin.z" to z,
    )

    private fun source(http: Http, cache: File = File(dir, "c${System.nanoTime()}")) = GithubOtaSource(cache, http, latestUrl, Dispatchers.Unconfined)

    @Test
    fun theLatestReleaseGivesTheVersionAndTheEntries() = runBlocking {
        val offer = source(FakeHttp(files())).latest()
        assertEquals("2.24.0", offer.version)
        assertEquals(setOf(Ota.ROLE_RECEIVER), offer.entries.keys)
        val e = offer.entries.getValue(Ota.ROLE_RECEIVER)
        assertEquals(wire.size.toLong(), e.wireSize)
        assertEquals(image.size.toLong(), e.imageSize)
        assertEquals(OtaRelease.sha256(image), e.sha256)
        assertEquals("https://example.org/dl/receiver.bin.z", offer.urls["receiver.bin.z"])
    }

    @Test
    fun theManifestMayListTheSenderToo() = runBlocking {
        val offer = source(FakeHttp(files(man = manifest(sender = true)))).latest()
        assertEquals(setOf(Ota.ROLE_RECEIVER, Ota.ROLE_SENDER), offer.entries.keys)
    }

    @Test
    fun aReleaseWithoutManifestIsNoOtaRelease() {
        val e = assertFailsWith<OtaFetchException> { runBlocking { source(FakeHttp(files(rel = release(withManifest = false)))).latest() } }
        assertEquals(OtaFetch.NO_PACKAGE, e.kind)
    }

    @Test
    fun brokenOrMismatchingJsonIsRefused() {
        fun kind(f: MutableMap<String, ByteArray>) = assertFailsWith<OtaFetchException> { runBlocking { source(FakeHttp(f)).latest() } }.kind
        assertEquals(OtaFetch.BAD_RELEASE, kind(files(rel = "not json")))
        assertEquals(OtaFetch.BAD_RELEASE, kind(files(rel = "{\"assets\":[]}")))
        assertEquals(OtaFetch.BAD_RELEASE, kind(files(rel = release(tag = "nightly"))))
        assertEquals(OtaFetch.BAD_MANIFEST, kind(files(man = "{")))
        assertEquals(OtaFetch.BAD_MANIFEST, kind(files(man = manifest(version = "2.23.0"))))
        assertEquals(OtaFetch.BAD_MANIFEST, kind(files(man = manifest(zsha = "abc"))))
        assertEquals(OtaFetch.BAD_MANIFEST, kind(files(man = manifest(wireSize = 0))))
        assertEquals(OtaFetch.BAD_MANIFEST, kind(files(man = manifest().replace("receiver.bin.z\"", "../x\""))))
    }

    @Test
    fun aNetworkErrorIsReportedAsSuch() {
        val f = files().also { it.remove(latestUrl) }
        assertEquals(OtaFetch.NETWORK, assertFailsWith<OtaFetchException> { runBlocking { source(FakeHttp(f)).latest() } }.kind)
    }

    @Test
    fun theImageIsCheckedAndCached() = runBlocking {
        val http = FakeHttp(files())
        val cache = File(dir, "cache1")
        val src = source(http, cache)
        val offer = src.latest()
        val img = src.image(offer, Ota.ROLE_RECEIVER)
        assertContentEquals(wire, img.wire)
        assertEquals("2.24.0", img.version)
        assertEquals(1, http.calls.count { it.endsWith("receiver.bin.z") })
        assertTrue(File(cache, "2.24.0-receiver.z").isFile)

        // The second call uses the file.
        src.image(offer, Ota.ROLE_RECEIVER)
        assertEquals(1, http.calls.count { it.endsWith("receiver.bin.z") })

        // A damaged cache file is replaced.
        File(cache, "2.24.0-receiver.z").writeBytes(wire.copyOf().also { it[3] = (it[3] + 1).toByte() })
        assertContentEquals(wire, src.image(offer, Ota.ROLE_RECEIVER).wire)
        assertEquals(2, http.calls.count { it.endsWith("receiver.bin.z") })
    }

    @Test
    fun aDownloadWithTheWrongHashOrSizeIsNotUsedOrCached() {
        val cache = File(dir, "cache2")
        val bad = wire.copyOf().also { it[10] = (it[10] + 1).toByte() }
        val src = source(FakeHttp(files(z = bad)), cache)
        val e = assertFailsWith<OtaFetchException> { runBlocking { src.image(src.latest(), Ota.ROLE_RECEIVER) } }
        assertEquals(OtaFetch.BAD_FILE, e.kind)
        assertTrue(cache.listFiles().orEmpty().isEmpty())

        val short = source(FakeHttp(files(z = wire.copyOf(wire.size - 1))), File(dir, "cache3"))
        assertEquals(OtaFetch.BAD_FILE, assertFailsWith<OtaFetchException> { runBlocking { short.image(short.latest(), Ota.ROLE_RECEIVER) } }.kind)
    }

    @Test
    fun aRoleWithoutEntryOrAssetHasNoImage() {
        val src = source(FakeHttp(files()))
        val e = assertFailsWith<OtaFetchException> { runBlocking { src.image(src.latest(), Ota.ROLE_SENDER) } }
        assertEquals(OtaFetch.NO_IMAGE, e.kind)

        val f = files(man = manifest(sender = true)).also { it.remove("https://example.org/dl/sender.bin.z") }
        val s2 = source(FakeHttp(f))
        // The asset list of the release still names it, so the download is tried and fails on the network.
        assertEquals(OtaFetch.NETWORK, assertFailsWith<OtaFetchException> { runBlocking { s2.image(s2.latest(), Ota.ROLE_SENDER) } }.kind)
    }

    @Test
    fun anOldCacheFileIsRemovedWhenANewVersionLoads() = runBlocking {
        val cache = File(dir, "cache4").also { it.mkdirs() }
        File(cache, "2.20.0-receiver.z").writeBytes(byteArrayOf(1))
        val src = source(FakeHttp(files()), cache)
        src.image(src.latest(), Ota.ROLE_RECEIVER)
        assertEquals(listOf("2.24.0-receiver.z"), cache.list().orEmpty().toList())
    }

    @Test
    fun theFileNameMustBeTheOneOfTheRole() {
        fun kind(man: String) = assertFailsWith<OtaFetchException> { runBlocking { source(FakeHttp(files(man = man))).latest() } }.kind
        // The sender entry names the receiver file, and other names.
        assertEquals(OtaFetch.BAD_MANIFEST, kind(manifest(sender = true).replace("\"sender.bin.z\"", "\"receiver.bin.z\"")))
        assertEquals(OtaFetch.BAD_MANIFEST, kind(manifest().replace("\"receiver.bin.z\"", "\"other.bin.z\"")))
        assertEquals(OtaFetch.BAD_MANIFEST, kind(manifest().replace("\"receiver.bin.z\"", "\"\"")))
    }

    @Test
    fun theDownloadIsBoundedByTheWireSizeOfTheEntryPlusOne() {
        val http = FakeHttp(files())
        val src = source(http)
        runBlocking { src.image(src.latest(), Ota.ROLE_RECEIVER) }
        assertEquals(wire.size + 1, http.limits["https://example.org/dl/receiver.bin.z"])

        // One byte too many is read and refused by the size check, more is cut off by the limit.
        val one = source(FakeHttp(files(z = wire + byteArrayOf(0))), File(dir, "cache5"))
        assertEquals(OtaFetch.BAD_FILE, assertFailsWith<OtaFetchException> { runBlocking { one.image(one.latest(), Ota.ROLE_RECEIVER) } }.kind)
        val two = source(FakeHttp(files(z = wire + byteArrayOf(0, 0))), File(dir, "cache6"))
        assertEquals(OtaFetch.NETWORK, assertFailsWith<OtaFetchException> { runBlocking { two.image(two.latest(), Ota.ROLE_RECEIVER) } }.kind)
    }

    @Test
    fun aStalledDownloadEndsAtTheDeadline() {
        val http = StalledHttp(FakeHttp(files()), "https://example.org/dl/receiver.bin.z")
        val src = GithubOtaSource(File(dir, "cache7"), http, latestUrl, Dispatchers.IO, imageDeadlineMs = 300)
        val e = assertFailsWith<OtaFetchException> { runBlocking { src.image(src.latest(), Ota.ROLE_RECEIVER) } }
        assertEquals(OtaFetch.NETWORK, e.kind)
        assertTrue(http.cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS), "the deadline disconnected the call")
    }

    @Test
    fun cancellingTheCallerDisconnectsTheDownload() = runBlocking {
        val http = StalledHttp(FakeHttp(files()), "https://example.org/dl/receiver.bin.z")
        val src = GithubOtaSource(File(dir, "cache8"), http, latestUrl, Dispatchers.IO)
        val offer = src.latest()
        val job = launch(Dispatchers.Default) { src.image(offer, Ota.ROLE_RECEIVER) }
        assertTrue(http.started.await(5, java.util.concurrent.TimeUnit.SECONDS))
        job.cancel()
        assertTrue(http.cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS), "the hook of the call ran")
        job.join()
        assertTrue(job.isCancelled)
    }
}
