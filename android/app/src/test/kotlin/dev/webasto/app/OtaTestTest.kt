package dev.webasto.app

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import webasto.protocol.Ota

@OptIn(ExperimentalCoroutinesApi::class)
class OtaTestTest {
    private val image = testImage(40_000)
    private val wire = zlib(image)
    private val k = ByteArray(32) { (it + 1).toByte() }
    private val base = 1_700_000_000_000L

    private fun tmp() = java.nio.file.Files.createTempDirectory("otatest").toFile().also { it.deleteOnExit() }

    private fun release(
        version: String = "2.99.0",
        zsha: String = OtaRelease.sha256(wire),
        file: ByteArray? = wire,
        manifest: String? = null,
    ): File = tmp().also { d ->
        val m = manifest ?: """{"version":"$version","receiver":{"file":"receiver.bin.z","wireSize":${wire.size},"imageSize":${image.size},"sha256":"${OtaRelease.sha256(image)}","zsha256":"$zsha"}}"""
        File(d, OtaRelease.MANIFEST).writeText(m)
        if (file != null) File(d, "receiver.bin.z").writeBytes(file)
    }

    @Test
    fun theLocalSourceReadsTheManifestAndTheFile() = runBlocking {
        val src = LocalOtaSource(release())
        val offer = src.latest()
        assertEquals("2.99.0", offer.version)
        assertEquals(setOf(Ota.ROLE_RECEIVER), offer.entries.keys)
        val img = src.image(offer, Ota.ROLE_RECEIVER)
        assertContentEquals(wire, img.wire)
        assertEquals(OtaRelease.sha256(image), img.entry.sha256)
    }

    @Test
    fun theVersionOfTheManifestIsTakenWithoutAPrefixOrTail() = runBlocking {
        assertEquals("2.99.0", LocalOtaSource(release(version = "v2.99.0-3-gabc")).latest().version)
    }

    @Test
    fun aMissingOrBrokenManifestIsRefused() = runBlocking {
        assertEquals(OtaFetch.NO_PACKAGE, assertFailsWith<OtaFetchException> { LocalOtaSource(tmp()).latest() }.kind)
        assertEquals(OtaFetch.BAD_MANIFEST, assertFailsWith<OtaFetchException> { LocalOtaSource(release(manifest = "{nope")).latest() }.kind)
        assertEquals(OtaFetch.BAD_MANIFEST, assertFailsWith<OtaFetchException> { LocalOtaSource(release(version = "next")).latest() }.kind)
    }

    @Test
    fun aBadOrMissingFileIsRefused() = runBlocking {
        val bad = LocalOtaSource(release(zsha = "00".repeat(32)))
        assertEquals(OtaFetch.BAD_FILE, assertFailsWith<OtaFetchException> { bad.image(bad.latest(), Ota.ROLE_RECEIVER) }.kind)
        val short = LocalOtaSource(release(file = wire.copyOf(wire.size - 1)))
        assertEquals(OtaFetch.BAD_FILE, assertFailsWith<OtaFetchException> { short.image(short.latest(), Ota.ROLE_RECEIVER) }.kind)
        val none = LocalOtaSource(release(file = null))
        assertEquals(OtaFetch.NO_IMAGE, assertFailsWith<OtaFetchException> { none.image(none.latest(), Ota.ROLE_RECEIVER) }.kind)
        // The manifest lists only the receiver.
        val rx = LocalOtaSource(release())
        assertEquals(OtaFetch.NO_IMAGE, assertFailsWith<OtaFetchException> { rx.image(rx.latest(), Ota.ROLE_SENDER) }.kind)
    }

    @Test
    fun theBadHashFlagChangesOnlyTheHashThatGoesToTheUnit() = runBlocking {
        val src = LocalOtaSource(release(), badHash = true)
        val img = src.image(src.latest(), Ota.ROLE_RECEIVER)
        assertEquals(OtaRelease.sha256(image).substring(1), img.entry.sha256.substring(1))
        assertTrue(img.entry.sha256 != OtaRelease.sha256(image))
        assertContentEquals(wire, img.wire)
    }

    @Test
    fun theDirectoryMustBeBelowTheFilesDir() {
        val files = tmp()
        val inside = File(files, "ota1").also { it.mkdirs() }
        File(files, "plain").writeText("x")
        assertEquals(inside.canonicalFile, otaTestDir(files, "ota1"))
        assertEquals(inside.canonicalFile, otaTestDir(files, inside.path))
        assertNull(otaTestDir(files, ".."))
        assertNull(otaTestDir(files, "ota1/../.."))
        assertNull(otaTestDir(files, "/"))
        assertNull(otaTestDir(files, "."))
        assertNull(otaTestDir(files, "missing"))
        assertNull(otaTestDir(files, "plain"))
    }

    @Test
    fun theRequestNeedsADebugBuildAndADirectory() {
        assertNull(otaTestRequest(false, "ota1", null, false))
        assertNull(otaTestRequest(true, null, null, false))
        assertNull(otaTestRequest(true, " ", null, false))
        val r = assertNotNull(otaTestRequest(true, "ota1", 40, true))
        assertEquals(40, r.cancelAt)
        assertTrue(r.badHash)
        assertNull(otaTestRequest(true, "ota1", 0, false)!!.cancelAt)
        assertNull(otaTestRequest(true, "ota1", 100, false)!!.cancelAt)
    }

    // ---- the driver on the fake unit ----

    private fun TestScope.session(rx: FakeReceiver) = GattSession("AA:BB:CC:DD:EE:FF", rx, k, backgroundScope, false, { base + currentTime })

    private suspend fun ready(s: DeviceSession, rx: FakeReceiver): DeviceSession {
        rx.statusBytes = { TestFrames.status(odometerKm = 1, phase = 1) }
        s.start()
        s.awaitReady()
        s.status.first { it != null }
        return s
    }

    private class Run(val lines: MutableList<String>, val done: CompletableDeferred<Unit>, val released: IntArray)

    private suspend fun TestScope.drive(rx: FakeReceiver, src: OtaSource, cancelAt: Int? = null): Run {
        val s = ready(session(rx), rx)
        val run = Run(mutableListOf(), CompletableDeferred(), intArrayOf(0))
        val driver = OtaTestDriver(
            backgroundScope, OtaRunner(backgroundScope, src, 60_000), begin = { run.lines.clear() },
            out = { run.lines.add(it); if (it.startsWith("OTATEST result=")) run.done.complete(Unit) },
            now = { base + currentTime },
        )
        assertTrue(driver.start(src, cancelAt, { run.released[0]++ }) { s })
        run.done.await()
        return run
    }

    private fun Run.result() = lines.single { it.startsWith("OTATEST result=") }

    @Test
    fun anUpdateRunLogsEveryPhaseAndTheNewVersion() = runTest {
        val rx = FakeReceiver(k)
        val run = drive(rx, LocalOtaSource(release()))
        val res = run.result()
        assertTrue(res.startsWith("OTATEST result=ok kind=done bytes=${wire.size} "), res)
        assertTrue(res.endsWith(" version=2.99.0"), res)
        assertContentEquals(image, rx.otaInstalled)
        val phases = run.lines.filter { it.startsWith("OTATEST phase=") }.map { it.substringAfter("phase=").substringBefore(' ') }
        assertEquals(listOf("check", "start", "stream", "finish", "reconnect"), phases.dedupeRuns())
        val pcts = run.lines.filter { " pct=" in it }.map { it.substringAfter("pct=").substringBefore(' ').toInt() }
        assertEquals((10..100 step 10).toList(), pcts)
        assertEquals(1, run.released[0])
    }

    @Test
    fun aWrongHashEndsAtFinishAndTheUnitKeepsItsFirmware() = runTest {
        val rx = FakeReceiver(k)
        val run = drive(rx, LocalOtaSource(release(), badHash = true))
        val res = run.result()
        assertTrue(res.startsWith("OTATEST result=error kind=finish-unsupported "), res)
        assertTrue(res.endsWith(" version=2.15.0"), res)
        assertNull(rx.otaInstalled)
        assertEquals(1, rx.otaFinishes)
    }

    @Test
    fun aCancelAtAPercentageStopsTheRunThroughTheNormalPath() = runTest {
        val rx = FakeReceiver(k)
        val run = drive(rx, LocalOtaSource(release()), cancelAt = 30)
        assertTrue(run.result().startsWith("OTATEST result=error kind=cancelled "), run.result())
        assertTrue(run.result().endsWith(" version=2.15.0"))
        assertEquals(1, rx.aborts)
        assertEquals(0, rx.otaFinishes)
        assertNull(rx.otaInstalled)
        assertTrue(run.lines.none { "pct=100" in it })
        assertEquals(1, run.released[0])
    }

    @Test
    fun aVersionThatIsNotNewerIsNotInstalled() = runTest {
        val rx = FakeReceiver(k)
        val run = drive(rx, LocalOtaSource(release(version = "2.15.0")))
        assertTrue(run.result().startsWith("OTATEST result=error kind=not-newer "), run.result())
        assertNull(rx.otaInstalled)
    }

    @Test
    fun aBrokenFileEndsWithItsKind() = runTest {
        val rx = FakeReceiver(k)
        val run = drive(rx, LocalOtaSource(release(zsha = "00".repeat(32))))
        assertTrue(run.result().startsWith("OTATEST result=error kind=bad-file "), run.result())
    }

    @Test
    fun noSessionIsAnError() = runTest {
        val lines = mutableListOf<String>()
        val done = CompletableDeferred<Unit>()
        var released = 0
        val src = LocalOtaSource(release())
        val d = OtaTestDriver(backgroundScope, OtaRunner(backgroundScope, src, 60_000), {}, { lines.add(it); done.complete(Unit) }, { base + currentTime })
        d.start(src, null, { released++ }) { null }
        done.await()
        assertEquals("OTATEST result=error kind=no-session bytes=0 ms=0 kbps=0.0 version=-", lines.single())
        assertEquals(1, released)
    }

    private fun List<String>.dedupeRuns(): List<String> = fold(mutableListOf()) { acc, x -> if (acc.lastOrNull() != x) acc.add(x); acc }
}
