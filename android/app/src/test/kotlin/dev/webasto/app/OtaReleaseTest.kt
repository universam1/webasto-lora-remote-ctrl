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
    private val latestUrl = "https://api.example.org/releases/latest"
    private val sumsUrl = "https://example.org/dl/SHA256SUMS"
    private val rxUrl = "https://example.org/dl/receiver.bin"
    private val txUrl = "https://example.org/dl/sender.bin"

    private fun sums(rx: String? = OtaRelease.sha256(image), tx: String? = null) = listOfNotNull(
        rx?.let { "$it  receiver.bin" }, tx?.let { "$it  sender.bin" }, "${"ab".repeat(32)}  receiver.bin.z", "${"cd".repeat(32)}  ota-manifest.json",
    ).joinToString("\n") + "\n"

    private fun release(tag: String = "v2.24.0", withSums: Boolean = true, withReceiver: Boolean = true, withSender: Boolean = false): String {
        val assets = mutableListOf<String>()
        if (withReceiver) assets.add("""{"name":"receiver.bin","browser_download_url":"$rxUrl","size":1}""")
        if (withSender) assets.add("""{"name":"sender.bin","browser_download_url":"$txUrl","size":1}""")
        if (withSums) assets.add("""{"name":"SHA256SUMS","browser_download_url":"$sumsUrl"}""")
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

    private val dir = java.nio.file.Files.createTempDirectory("ota-test").toFile().also { it.deleteOnExit() }

    private fun files(rel: String = release(), sum: String = sums(), raw: ByteArray = image) = mutableMapOf(
        latestUrl to rel.toByteArray(),
        sumsUrl to sum.toByteArray(),
        rxUrl to raw,
        txUrl to raw,
    )

    private fun source(http: Http, cache: File = File(dir, "c${System.nanoTime()}")) = GithubOtaSource(cache, http, latestUrl, Dispatchers.Unconfined)

    private fun inflate(wire: ByteArray): ByteArray {
        val i = java.util.zip.Inflater()
        i.setInput(wire)
        val out = ByteArray(image.size + 16)
        val n = i.inflate(out)
        assertTrue(i.finished())
        i.end()
        return out.copyOf(n)
    }

    @Test
    fun theLatestReleaseGivesTheVersionAndTheEntries() = runBlocking {
        val offer = source(FakeHttp(files())).latest()
        assertEquals("2.24.0", offer.version)
        assertEquals(setOf(Ota.ROLE_RECEIVER), offer.entries.keys)
        val e = offer.entries.getValue(Ota.ROLE_RECEIVER)
        assertEquals("receiver.bin", e.file)
        assertEquals(OtaRelease.sha256(image), e.sha256)
        assertEquals(rxUrl, offer.urls["receiver.bin"])
    }

    @Test
    fun theReleaseMayCarryTheSenderToo() = runBlocking {
        val offer = source(FakeHttp(files(rel = release(withSender = true), sum = sums(tx = OtaRelease.sha256(image))))).latest()
        assertEquals(setOf(Ota.ROLE_RECEIVER, Ota.ROLE_SENDER), offer.entries.keys)
    }

    @Test
    fun theLightImageIsListedAndLoaded() = runBlocking {
        val url = "https://example.org/dl/light.bin"
        val rel = release().replace("\"assets\":[", "\"assets\":[{\"name\":\"light.bin\",\"browser_download_url\":\"$url\"},")
        val f = files(rel = rel, sum = sums() + "${OtaRelease.sha256(image)}  light.bin\n").also { it[url] = image }
        val src = source(FakeHttp(f))
        val loaded = src.image(src.latest(), Ota.ROLE_LIGHT)
        assertContentEquals(image, inflate(loaded.wire))
    }

    @Test
    fun aReleaseWithoutSumsOrImagesIsNoOtaRelease() {
        fun kind(f: MutableMap<String, ByteArray>) = assertFailsWith<OtaFetchException> { runBlocking { source(FakeHttp(f)).latest() } }.kind
        assertEquals(OtaFetch.NO_PACKAGE, kind(files(rel = release(withSums = false))))
        assertEquals(OtaFetch.NO_PACKAGE, kind(files(rel = release(withReceiver = false))))
    }

    @Test
    fun brokenOrMismatchingJsonIsRefused() {
        fun kind(f: MutableMap<String, ByteArray>) = assertFailsWith<OtaFetchException> { runBlocking { source(FakeHttp(f)).latest() } }.kind
        assertEquals(OtaFetch.BAD_RELEASE, kind(files(rel = "not json")))
        assertEquals(OtaFetch.BAD_RELEASE, kind(files(rel = "{\"assets\":[]}")))
        assertEquals(OtaFetch.BAD_RELEASE, kind(files(rel = release(tag = "nightly"))))
        // The image is listed but its hash is not, or malformed.
        assertEquals(OtaFetch.BAD_SUMS, kind(files(sum = sums(rx = null))))
        assertEquals(OtaFetch.BAD_SUMS, kind(files(sum = sums(rx = "abc"))))
        assertEquals(OtaFetch.BAD_SUMS, kind(files(sum = "")))
    }

    @Test
    fun theHashOfAnotherFileIsNotTaken() {
        // receiver.bin.z and ota-manifest.json lines of an older release never count for receiver.bin.
        val e = assertFailsWith<OtaFetchException> { runBlocking { source(FakeHttp(files(sum = sums(rx = null)))).latest() } }
        assertEquals(OtaFetch.BAD_SUMS, e.kind)
    }

    @Test
    fun aNetworkErrorIsReportedAsSuch() {
        val f = files().also { it.remove(latestUrl) }
        assertEquals(OtaFetch.NETWORK, assertFailsWith<OtaFetchException> { runBlocking { source(FakeHttp(f)).latest() } }.kind)
    }

    @Test
    fun theImageIsCheckedCompressedAndCached() = runBlocking {
        val http = FakeHttp(files())
        val cache = File(dir, "cache1")
        val src = source(http, cache)
        val offer = src.latest()
        val img = src.image(offer, Ota.ROLE_RECEIVER)
        assertContentEquals(image, inflate(img.wire))
        assertEquals(image.size.toLong(), img.imageSize)
        assertEquals(OtaRelease.sha256(image), img.sha256)
        assertEquals("2.24.0", img.version)
        assertEquals(1, http.calls.count { it == rxUrl })
        assertTrue(File(cache, "2.24.0-receiver.bin").isFile)

        // The second call uses the file.
        src.image(offer, Ota.ROLE_RECEIVER)
        assertEquals(1, http.calls.count { it == rxUrl })

        // A damaged cache file is replaced.
        File(cache, "2.24.0-receiver.bin").writeBytes(image.copyOf().also { it[3] = (it[3] + 1).toByte() })
        assertContentEquals(image, inflate(src.image(offer, Ota.ROLE_RECEIVER).wire))
        assertEquals(2, http.calls.count { it == rxUrl })
    }

    @Test
    fun theWireIsAZlibStreamAsTheDeviceExpectsIt() {
        val z = OtaRelease.compress(image)
        // RFC 1950 header of level 9 with a 32 KB window, same as the former CI step wrote.
        assertEquals(0x78, z[0].toInt() and 0xFF)
        assertEquals(0xDA, z[1].toInt() and 0xFF)
        assertContentEquals(image, inflate(z))
        // The cancel hook runs between the blocks.
        assertFailsWith<IllegalStateException> { OtaRelease.compress(image) { throw IllegalStateException("stop") } }
        // A stream that does not shrink is still valid.
        val noise = ByteArray(3000) { (it * 7919 % 251).toByte() }
        assertTrue(OtaRelease.compress(noise).isNotEmpty())
    }

    @Test
    fun aDownloadWithTheWrongHashIsNotUsedOrCached() {
        val cache = File(dir, "cache2")
        val bad = image.copyOf().also { it[10] = (it[10] + 1).toByte() }
        val src = source(FakeHttp(files(raw = bad)), cache)
        val e = assertFailsWith<OtaFetchException> { runBlocking { src.image(src.latest(), Ota.ROLE_RECEIVER) } }
        assertEquals(OtaFetch.BAD_FILE, e.kind)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun aFileThatIsNoEspImageIsRefusedEvenWithTheRightHash() {
        val notImage = ByteArray(2000) { 7 }
        val src = source(FakeHttp(files(sum = sums(rx = OtaRelease.sha256(notImage)), raw = notImage)), File(dir, "cache3"))
        assertEquals(OtaFetch.BAD_FILE, assertFailsWith<OtaFetchException> { runBlocking { src.image(src.latest(), Ota.ROLE_RECEIVER) } }.kind)
    }

    @Test
    fun aRoleWithoutEntryHasNoImage() {
        val src = source(FakeHttp(files()))
        val e = assertFailsWith<OtaFetchException> { runBlocking { src.image(src.latest(), Ota.ROLE_SENDER) } }
        assertEquals(OtaFetch.NO_IMAGE, e.kind)
    }

    @Test
    fun anOldCacheFileIsRemovedWhenANewVersionLoads() = runBlocking {
        val cache = File(dir, "cache4").also { it.mkdirs() }
        File(cache, "2.20.0-receiver.z").writeBytes(byteArrayOf(1))
        File(cache, "2.20.0-receiver.bin").writeBytes(byteArrayOf(1))
        val src = source(FakeHttp(files()), cache)
        src.image(src.latest(), Ota.ROLE_RECEIVER)
        assertEquals(listOf("2.24.0-receiver.bin"), cache.list().orEmpty().toList())
    }

    @Test
    fun theDownloadIsBoundedByTheLimitOfAnImage() {
        val http = FakeHttp(files())
        val src = source(http)
        runBlocking { src.image(src.latest(), Ota.ROLE_RECEIVER) }
        assertEquals(OtaRelease.IMAGE_MAX + 1, http.limits[rxUrl])

        // Above the limit the download is cut off.
        val big = ByteArray(OtaRelease.IMAGE_MAX + 2).also { it[0] = 0xE9.toByte() }
        val over = source(FakeHttp(files(sum = sums(rx = OtaRelease.sha256(big)), raw = big)), File(dir, "cache5"))
        assertEquals(OtaFetch.NETWORK, assertFailsWith<OtaFetchException> { runBlocking { over.image(over.latest(), Ota.ROLE_RECEIVER) } }.kind)
    }

    @Test
    fun aStalledDownloadEndsAtTheDeadline() {
        val http = StalledHttp(FakeHttp(files()), rxUrl)
        val src = GithubOtaSource(File(dir, "cache7"), http, latestUrl, Dispatchers.IO, imageDeadlineMs = 300)
        val e = assertFailsWith<OtaFetchException> { runBlocking { src.image(src.latest(), Ota.ROLE_RECEIVER) } }
        assertEquals(OtaFetch.NETWORK, e.kind)
        assertTrue(http.cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS), "the deadline disconnected the call")
    }

    @Test
    fun cancellingTheCallerDisconnectsTheDownload() = runBlocking {
        val http = StalledHttp(FakeHttp(files()), rxUrl)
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
