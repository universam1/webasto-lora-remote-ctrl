package dev.webasto.app

import java.security.MessageDigest
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import webasto.protocol.Bulk
import webasto.protocol.BulkFailure
import webasto.protocol.CmdResult
import webasto.protocol.Ota
import webasto.protocol.Proto
import webasto.protocol.Role

fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

fun zlib(b: ByteArray): ByteArray {
    val d = Deflater(9)
    d.setInput(b)
    d.finish()
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (!d.finished()) out.write(buf, 0, d.deflate(buf))
    d.end()
    return out.toByteArray()
}

// An image-like blob: the first byte 0xE9, half noise (does not compress), half a repeating pattern (does).
fun testImage(n: Int): ByteArray {
    val noise = Bulk.payload(n / 2, seed = 7, image = true)
    val pattern = ByteArray(n - n / 2) { ((it / 3) * 5).toByte() }
    return noise + pattern
}

class FakeSource(var offer: OtaOffer? = null, var error: OtaFetchException? = null, val images: MutableMap<Int, ByteArray> = mutableMapOf(), val sizes: MutableMap<Int, Long> = mutableMapOf()) : OtaSource {
    var latestCalls = 0
    var imageCalls = 0

    override suspend fun latest(): OtaOffer {
        latestCalls++
        error?.let { throw it }
        return offer!!
    }

    override suspend fun image(offer: OtaOffer, role: Int): OtaImage {
        imageCalls++
        error?.let { throw it }
        return OtaImage(offer.version, role, offer.entries.getValue(role).sha256, sizes.getValue(role), images.getValue(role))
    }

    companion object {
        // shaOverride: a wrong hash of the image.
        fun of(version: String, image: ByteArray, role: Int = Ota.ROLE_RECEIVER, shaOverride: String? = null): FakeSource {
            val wire = zlib(image)
            val e = OtaEntry("x.bin", shaOverride ?: OtaRelease.sha256(image))
            return FakeSource(OtaOffer(version, mapOf(role to e), emptyMap()), images = mutableMapOf(role to wire), sizes = mutableMapOf(role to image.size.toLong()))
        }
    }
}

fun Phrase?.resId(): Int? = (this as? Phrase.Res)?.id

@OptIn(ExperimentalCoroutinesApi::class)
class OtaSessionTest {
    private val k = ByteArray(32) { (it + 1).toByte() }
    private val base = 1_700_000_000_000L

    private fun TestScope.session(rx: FakeReceiver) = GattSession("AA:BB:CC:DD:EE:FF", rx, k, backgroundScope, false, { base + currentTime })

    // The status of an idle heater, in the session before the first command.
    private suspend fun ready(s: DeviceSession, rx: FakeReceiver, phase: Int = 1): DeviceSession {
        rx.statusBytes = { TestFrames.status(odometerKm = 1, phase = phase) }
        s.start()
        s.awaitReady()
        s.status.first { it != null }
        return s
    }

    private fun TestScope.runner(src: OtaSource, reconnectMs: Long = 60_000) = OtaRunner(backgroundScope, src, reconnectMs)

    private suspend fun OtaRunner.finished() = state.first { !it.active }

    private fun FakeReceiver.otaOps() = received.filter { (it[0].toInt() and 0xFF) == Proto.OP_BULK }.map { it[2].toInt() and 0xFF }

    @Test
    fun theWholeFlowSendsTheImageFinishesAndWaitsForTheNewVersion() = runTest {
        val rx = FakeReceiver(k)
        val s = ready(session(rx), rx)
        val image = testImage(120_000)
        val src = FakeSource.of("2.99.0", image)
        val r = runner(src)
        val seen = mutableListOf<OtaRun>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { r.state.collect { seen.add(it.run) } }
        var released = 0

        assertTrue(r.install("2.15.0", Role.RECEIVER, { released++ }) { s })
        val st = r.finished()

        assertEquals(OtaRun.DONE, st.run, "${st.message.resId()}")
        assertEquals(Tone.OK, st.tone)
        assertEquals(R.string.ota_done, st.message.resId())
        assertContentEquals(image, rx.otaInstalled)
        assertEquals("2.99.0", s.info.value?.fw)
        assertEquals(1, released)
        assertEquals(listOf(2, 3), rx.otaOps())
        assertEquals(0, rx.aborts)
        assertFalse(rx.bulkOpen)
        assertTrue(listOf(OtaRun.DOWNLOADING, OtaRun.STARTING, OtaRun.SENDING, OtaRun.FINISHING, OtaRun.RESTARTING, OtaRun.DONE).all { it in seen }, "$seen")

        // OtaStart: role 1 (receiver), flags 1 (zlib), wire and image size, the digest of the image, window 8192.
        val start = rx.received.first { (it[0].toInt() and 0xFF) == Proto.OP_BULK && it[2].toInt() == 2 }
        val wire = src.images.getValue(Ota.ROLE_RECEIVER)
        assertEquals(1, start[3].toInt())
        assertEquals(1, start[4].toInt())
        assertEquals(wire.size.toLong(), (0 until 4).sumOf { (start[5 + it].toLong() and 0xFF) shl (8 * it) })
        assertEquals(image.size.toLong(), (0 until 4).sumOf { (start[9 + it].toLong() and 0xFF) shl (8 * it) })
        assertContentEquals(sha256(image), start.copyOfRange(13, 45))
        assertEquals(Ota.WINDOW, (start[45].toInt() and 0xFF) or ((start[46].toInt() and 0xFF) shl 8))
        // Frames of 240 bytes with the offset, high priority during the transfer and back to normal.
        assertEquals(Ota.PAYLOAD + Bulk.HEADER, rx.bulkWrites.max())
        assertEquals(listOf(true, false), rx.priorities)
        assertFalse(Proto.BULK_UUID in rx.subscribed)
    }

    @Test
    fun anImageThatDoesNotCompressStillArrives() = runTest {
        val rx = FakeReceiver(k)
        val s = ready(session(rx), rx)
        val image = Bulk.payload(50_000, seed = 3, image = true)
        val r = runner(FakeSource.of("2.99.0", image))
        r.install("2.15.0", Role.RECEIVER) { s }
        assertEquals(OtaRun.DONE, r.finished().run)
        assertContentEquals(image, rx.otaInstalled)
    }

    @Test
    fun aWrongHashInTheManifestFailsAtFinishAndLeavesTheUnitAlone() = runTest {
        val rx = FakeReceiver(k)
        val s = ready(session(rx), rx)
        val image = testImage(60_000)
        val r = runner(FakeSource.of("2.99.0", image, shaOverride = "00".repeat(32)))
        var released = 0
        r.install("2.15.0", Role.RECEIVER, { released++ }) { s }
        val st = r.finished()

        assertEquals(OtaRun.FAILED, st.run)
        assertEquals(R.string.ota_err_image, st.message.resId())
        assertNull(rx.otaInstalled)
        assertEquals("2.15.0", s.info.value?.fw)
        assertEquals(1, rx.otaFinishes)
        assertFalse(rx.bulkOpen)
        assertEquals(1, released)
        // The link is free again.
        assertFalse(s.busy.value)
        assertTrue(s.console("status").ok)
    }

    @Test
    fun lostFramesAreNakedAndTheImageStillArrivesWhole() = runTest {
        val rx = FakeReceiver(k).also { it.bulkDrop = setOf(5, 60) }
        val s = ready(session(rx), rx)
        val image = Bulk.payload(80_000, seed = 11, image = true)
        val wire = zlib(image)
        val req = OtaRequest(Ota.ROLE_RECEIVER, wire, image.size.toLong(), sha256(image))
        val res = s.ota(req)

        assertTrue(res.ok, "${res.stage} ${res.failure} ${res.detail}")
        assertTrue(res.bulk!!.naks >= 2, "naks ${res.bulk!!.naks}")
        assertEquals(webasto.protocol.BulkCrc.OK, res.bulk!!.crc)
        assertContentEquals(image, rx.otaInstalled)
    }

    @Test
    fun aCancelMidStreamSendsAbortAndTheUnitDropsTheTransfer() = runTest {
        val rx = FakeReceiver(k)
        val s = ready(session(rx), rx)
        val image = Bulk.payload(150_000, seed = 5, image = true)
        val r = runner(FakeSource.of("2.99.0", image))
        var released = 0
        rx.onBulkFrame = { if (it.bulkWrites.size == 40) r.cancel() }
        r.install("2.15.0", Role.RECEIVER, { released++ }) { s }
        val st = r.finished()

        assertEquals(OtaRun.IDLE, st.run)
        assertEquals(R.string.ota_cancelled, st.message.resId())
        assertEquals(1, rx.aborts)
        assertFalse(rx.bulkOpen)
        assertEquals(0, rx.otaFinishes)
        assertNull(rx.otaInstalled)
        assertEquals(1, released)
        assertFalse(s.busy.value)
        assertTrue(s.console("status").ok)
        // A new run starts over from the first byte.
        rx.onBulkFrame = {}
        r.install("2.15.0", Role.RECEIVER) { s }
        assertEquals(OtaRun.DONE, r.finished().run)
        assertContentEquals(image, rx.otaInstalled)
    }

    @Test
    fun theUnitRefusingTheStartIsShownWithItsReason() = runTest {
        val rx = FakeReceiver(k).also { it.bulkRefuse = CmdResult.BUSY }
        val s = ready(session(rx), rx)
        val r = runner(FakeSource.of("2.99.0", testImage(20_000)))
        r.install("2.15.0", Role.RECEIVER) { s }
        assertEquals(R.string.ota_err_busy, r.finished().message.resId())

        rx.bulkRefuse = CmdResult.LOW_MEMORY
        r.install("2.15.0", Role.RECEIVER) { s }
        assertEquals(R.string.ota_err_memory, r.finished().message.resId())
        assertEquals(0, rx.aborts, "a refused start leaves nothing open")
    }

    @Test
    fun aRoleTheUnitDoesNotHaveIsRefusedAtTheStart() = runTest {
        val rx = FakeReceiver(k)
        val s = ready(session(rx), rx)
        val image = testImage(20_000)
        val res = s.ota(OtaRequest(Ota.ROLE_SENDER, zlib(image), image.size.toLong(), sha256(image)))
        assertFalse(res.ok)
        assertEquals(OtaStage.START, res.stage)
        assertEquals(CmdResult.UNSUPPORTED, res.code)
        assertEquals(R.string.ota_err_refused, OtaRunner.failurePhrase(res).resId())
        assertNull(rx.otaInstalled)
    }

    @Test
    fun aBrokenZlibStreamIsRejectedByTheUnit() = runTest {
        val rx = FakeReceiver(k)
        val s = ready(session(rx), rx)
        val image = testImage(20_000)
        val wire = zlib(image).also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0x55).toByte() }
        val res = s.ota(OtaRequest(Ota.ROLE_RECEIVER, wire, image.size.toLong(), sha256(image)))
        assertFalse(res.ok)
        assertEquals(OtaStage.SEND, res.stage)
        assertEquals(R.string.ota_err_image, OtaRunner.failurePhrase(res).resId())
        assertNull(rx.otaInstalled)
        assertFalse(rx.bulkOpen)
    }

    @Test
    fun aLinkThatDropsInsteadOfAnsweringFinishStillEndsInTheNewVersion() = runTest {
        val rx = FakeReceiver(k)
        val s = ready(session(rx), rx)
        rx.handler = { op, _, args ->
            if (op == Proto.OP_BULK && args[0].toInt() == 3) {
                rx.fw = "2.99.0"
                rx.dropLink("Neustart")
                true
            } else false
        }
        val r = runner(FakeSource.of("2.99.0", testImage(30_000)))
        r.install("2.15.0", Role.RECEIVER) { s }
        val st = r.finished()
        assertEquals(OtaRun.DONE, st.run, "${st.message.resId()}")
        assertEquals("2.99.0", s.info.value?.fw)
    }

    @Test
    fun aUnitThatNeverComesBackIsReportedAfterTheWait() = runTest {
        val rx = FakeReceiver(k).also { it.otaRestart = false }
        val s = ready(session(rx), rx)
        val r = runner(FakeSource.of("2.99.0", testImage(30_000)), reconnectMs = 5_000)
        r.install("2.15.0", Role.RECEIVER) { s }
        val st = r.finished()
        assertEquals(OtaRun.FAILED, st.run)
        assertEquals(R.string.ota_err_no_return, st.message.resId())
    }

    @Test
    fun aUnitThatComesBackWithTheOldVersionIsReported() = runTest {
        val rx = FakeReceiver(k).also { it.otaNewFw = "2.15.0" }
        val s = ready(session(rx), rx)
        val r = runner(FakeSource.of("2.99.0", testImage(30_000)))
        r.install("2.15.0", Role.RECEIVER) { s }
        val st = r.finished()
        assertEquals(OtaRun.FAILED, st.run)
        assertEquals(R.string.ota_err_version, st.message.resId())
    }

    @Test
    fun aRunningHeaterBlocksBeforeAnythingIsSent() = runTest {
        val rx = FakeReceiver(k)
        val s = ready(session(rx), rx, phase = 2)
        val r = runner(FakeSource.of("2.99.0", testImage(30_000)))
        var released = 0
        r.install("2.15.0", Role.RECEIVER, { released++ }) { s }
        val st = r.finished()
        assertEquals(OtaRun.FAILED, st.run)
        assertEquals(R.string.ota_heater, st.message.resId())
        assertTrue(rx.otaOps().isEmpty())
        assertEquals(1, released)
    }

    @Test
    fun aSenderGetsTheSenderImage() = runTest {
        val rx = FakeReceiver(k, role = Role.SENDER)
        val s = ready(session(rx), rx)
        val image = testImage(30_000)
        val r = runner(FakeSource.of("2.99.0", image, role = Ota.ROLE_SENDER))
        r.install("2.15.0", Role.SENDER) { s }
        assertEquals(OtaRun.DONE, r.finished().run)
        assertContentEquals(image, rx.otaInstalled)
        val start = rx.received.first { (it[0].toInt() and 0xFF) == Proto.OP_BULK && it[2].toInt() == 2 }
        assertEquals(2, start[3].toInt())
    }

    @Test
    fun theUnitOfAnotherRoleThanTheImageIsRefusedLocally() = runTest {
        val rx = FakeReceiver(k, role = Role.SENDER)
        val s = ready(session(rx), rx)
        val r = runner(FakeSource.of("2.99.0", testImage(30_000)))
        // The page asked for a receiver image, the session is a sender.
        r.install("2.15.0", Role.RECEIVER) { s }
        assertEquals(R.string.ota_err_wrong_unit, r.finished().message.resId())
        assertTrue(rx.otaOps().isEmpty())
    }

    @Test
    fun nothingHappensWithoutANewerVersionOrASession() = runTest {
        val rx = FakeReceiver(k)
        val s = ready(session(rx), rx)
        val r = runner(FakeSource.of("2.15.0", testImage(30_000)))
        r.install("2.15.0", Role.RECEIVER) { s }
        assertEquals(R.string.ota_current, r.finished().message.resId())
        assertTrue(rx.otaOps().isEmpty())

        val r2 = runner(FakeSource.of("2.99.0", testImage(30_000)))
        r2.install("2.15.0", Role.RECEIVER) { null }
        assertEquals(R.string.ota_err_not_connected, r2.finished().message.resId())
    }

    @Test
    fun aFailedLookupIsShownAndAnUnknownRoleIsRefused() = runTest {
        val src = FakeSource(error = OtaFetchException(OtaFetch.NO_PACKAGE, "x"))
        val r = runner(src)
        r.install("2.15.0", Role.RECEIVER) { null }
        assertEquals(R.string.ota_err_no_package, r.finished().message.resId())
        r.install("2.15.0", 9) { null }
        assertEquals(R.string.ota_err_role, r.finished().message.resId())
    }

    @Test
    fun checkSaysWhetherTheNewestReleaseIsNewer() = runTest {
        val src = FakeSource.of("2.99.0", testImage(1000))
        val r = runner(src)
        assertTrue(r.check("2.15.0", Role.RECEIVER))
        var st = r.state.first { it.run == OtaRun.IDLE && it.latest != null }
        assertEquals("2.99.0", st.latest)
        assertEquals(R.string.ota_available, st.message.resId())

        r.check("2.99.0-3-gabc1234", Role.RECEIVER)
        st = r.state.first { it.run == OtaRun.IDLE && it.message.resId() == R.string.ota_current }
        assertEquals(Tone.OK, st.tone)

        // The release has no image for a sender.
        r.check("2.15.0", Role.SENDER)
        st = r.state.first { it.run == OtaRun.IDLE && it.message.resId() == R.string.ota_err_no_image }
        assertEquals(Tone.ERR, st.tone)

        src.error = OtaFetchException(OtaFetch.NETWORK, "offline")
        r.check("2.15.0", Role.RECEIVER)
        st = r.state.first { it.message.resId() == R.string.ota_err_network }
        assertEquals(Tone.ERR, st.tone)
    }

    @Test
    fun theLinkStaysReservedForFinishAndOnlyOneRunAtATime() = runTest {
        val rx = FakeReceiver(k)
        val s = ready(session(rx), rx)
        val r = runner(FakeSource.of("2.99.0", testImage(60_000)))
        assertTrue(r.install("2.15.0", Role.RECEIVER) { s })
        assertFalse(r.install("2.15.0", Role.RECEIVER) { s })
        assertFalse(r.check("2.15.0", Role.RECEIVER))
        r.finished()
        assertNotNull(rx.otaInstalled)
    }

    @Test
    fun theUnitOfTheSessionDecidesWhetherItIsAnUpdate() = runTest {
        // The tap saw 2.15.0, the unit behind the link already runs the release.
        val rx = FakeReceiver(k, fw = "2.99.0")
        val s = ready(session(rx), rx)
        val r = runner(FakeSource.of("2.99.0", testImage(30_000)))
        r.install("2.15.0", Role.RECEIVER) { s }
        val st = r.finished()
        assertEquals(OtaRun.IDLE, st.run)
        assertEquals(R.string.ota_current, st.message.resId())
        assertTrue(rx.otaOps().isEmpty())
    }

    @Test
    fun theInstallLoadsTheNewestReleaseAgainInsteadOfTheOneOfTheCheck() = runTest {
        val rx = FakeReceiver(k)
        val s = ready(session(rx), rx)
        val old = testImage(30_000)
        val newer = Bulk.payload(40_000, seed = 9, image = true)
        val src = FakeSource.of("2.98.0", old)
        val r = runner(src)
        r.check("2.15.0", Role.RECEIVER)
        r.state.first { it.latest == "2.98.0" && it.run == OtaRun.IDLE }
        assertEquals(1, src.latestCalls)

        val fresh = FakeSource.of("2.99.0", newer)
        src.offer = fresh.offer
        src.images.putAll(fresh.images)
        src.sizes.putAll(fresh.sizes)
        r.install("2.15.0", Role.RECEIVER) { s }
        assertEquals(OtaRun.DONE, r.finished().run)
        assertEquals(2, src.latestCalls)
        assertContentEquals(newer, rx.otaInstalled)
    }

    @Test
    fun aFinishThatIsNotAnsweredOnALiveLinkIsAFailureWithAbort() = runTest {
        val rx = FakeReceiver(k)
        val s = ready(session(rx), rx)
        rx.handler = { op, _, args -> op == Proto.OP_BULK && args[0].toInt() == 3 }
        val r = runner(FakeSource.of("2.99.0", testImage(30_000)), reconnectMs = 90_000)
        var released = 0
        r.install("2.15.0", Role.RECEIVER, { released++ }) { s }
        val st = r.finished()
        assertEquals(OtaRun.FAILED, st.run)
        assertEquals(R.string.ota_err_timeout, st.message.resId())
        assertEquals(1, rx.aborts)
        assertTrue(currentTime < 60_000, "no wait for the reconnect, took $currentTime ms")
        assertEquals(1, released)
        assertFalse(s.busy.value)
        assertNull(rx.otaInstalled)
    }
}
