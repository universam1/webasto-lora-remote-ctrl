package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import webasto.protocol.Bulk
import webasto.protocol.BulkCrc
import webasto.protocol.BulkFailure
import webasto.protocol.BulkMatrix
import webasto.protocol.BulkParams
import webasto.protocol.CmdResult
import webasto.protocol.Proto
import webasto.protocol.Role

@OptIn(ExperimentalCoroutinesApi::class)
class BulkSessionTest {
    private val k = ByteArray(32) { (it + 1).toByte() }
    private val base = 1_700_000_000_000L

    private fun TestScope.session(rx: FakeReceiver) = GattSession("AA:BB:CC:DD:EE:FF", rx, k, backgroundScope, false, { base + currentTime })

    private suspend fun ready(s: DeviceSession) { s.start(); s.awaitReady() }

    private fun params(mtu: Int = 247, frame: Int = 240, window: Int = 4096, total: Int = 20_000, mode: Int = 0, timeoutMs: Long = 30_000) =
        BulkParams(mtu, frame, window, highPriority = true, mode = mode, total = total, timeoutMs = timeoutMs)

    private fun FakeReceiver.bulkOps() = received.filter { (it[0].toInt() and 0xFF) == Proto.OP_BULK }

    @Test
    fun aCleanRunReportsTheDeviceTimesAndAChecksumThatMatches() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        val r = s.bulkTest(params(total = 20_000, window = 4096))

        assertTrue(r.ok, "${r.failure} ${r.detail}")
        assertEquals(BulkCrc.OK, r.crc)
        assertEquals(0, r.naks)
        assertEquals(1234L, r.rxMs)
        assertEquals(56L, r.flashMs)
        assertEquals(20_000, r.bytes)
        assertEquals(240, r.frame)
        assertEquals(247, r.mtu)
        assertContentEquals(Bulk.payload(20_000), rx.bulkData.toByteArray())
        // TEST [sub 1][mode 0][total u32 LE = 20000][window u16 LE = 4096]
        val t = rx.bulkOps().single()
        assertEquals("01" + "00" + "204e0000" + "0010", t.copyOfRange(2, t.size).joinToString("") { "%02x".format(it) })
        assertTrue(rx.bulkWrites.all { it <= 240 + 4 })
        // The test leaves nothing behind: no BULK subscription, balanced priority, the command is free again.
        assertFalse(Proto.BULK_UUID in rx.subscribed)
        assertEquals(listOf(true, false), rx.priorities)
        assertFalse(s.busy.value)
        assertTrue(s.console("status").ok)
    }

    @Test
    fun lostFramesAreNakedAndResentUntilTheDataIsComplete() = runTest {
        val rx = FakeReceiver(k).also { it.bulkDrop = setOf(5, 40) }
        val s = session(rx)
        ready(s)
        val r = s.bulkTest(params(total = 60_000, window = 8192))
        assertTrue(r.ok, "${r.failure} ${r.detail}")
        assertTrue(r.naks >= 2, "naks ${r.naks}")
        assertEquals(BulkCrc.OK, r.crc)
        assertContentEquals(Bulk.payload(60_000), rx.bulkData.toByteArray())
    }

    @Test
    fun lostLastFramesWithoutANakAreSentAgainAfterAStall() = runTest {
        // The tail of the data is lost and no later frame makes the device NAK.
        val rx = FakeReceiver(k).also { it.bulkDrop = setOf(83) }
        val s = session(rx)
        ready(s)
        val r = s.bulkTest(params(total = 20_000, window = 4096))
        assertTrue(r.ok, "${r.failure} ${r.detail}")
        // The resend from the last ACK overlaps what the device has; its NAK moves the sender on.
        assertTrue(r.naks >= 1)
        assertContentEquals(Bulk.payload(20_000), rx.bulkData.toByteArray())
    }

    @Test
    fun flashModeSendsAnImageAndTheFrameIsCapped() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        val r = s.bulkTest(params(mtu = 512, frame = 600, total = 10_000, mode = 1))
        assertTrue(r.ok, "${r.failure} ${r.detail}")
        assertEquals(505, r.frame)
        assertContentEquals(Bulk.payload(10_000, image = true), rx.bulkData.toByteArray())
        assertEquals(0xE9, rx.bulkData.toByteArray()[0].toInt() and 0xFF)
    }

    @Test
    fun theFrameIsCappedToTheFirmwareLimitOfTheWholeFrame() = runTest {
        val rx = FakeReceiver(k).also { it.grantedMtu = 700 }
        val s = session(rx)
        ready(s)
        val r = s.bulkTest(params(mtu = 700, frame = 600, total = 5_000))
        assertTrue(r.ok, "${r.failure} ${r.detail}")
        assertEquals(700, r.mtu)
        assertEquals(Bulk.MAX_FRAME - Bulk.HEADER, r.frame)
        assertTrue(rx.bulkWrites.all { it <= Bulk.MAX_FRAME - Bulk.HEADER + Bulk.HEADER })
    }

    @Test
    fun theFrameIsCappedToTheNegotiatedMtu() = runTest {
        val rx = FakeReceiver(k).also { it.grantedMtu = 100 }
        val s = session(rx)
        ready(s)
        val r = s.bulkTest(params(frame = 240, total = 5_000))
        assertTrue(r.ok)
        assertEquals(100, r.mtu)
        assertEquals(Bulk.maxPayload(100), r.frame)
        assertTrue(rx.bulkWrites.all { it <= Bulk.maxPayload(100) + 4 })
    }

    @Test
    fun anotherMtuReconnectsOnceAndTheNormalOneComesBack() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        assertEquals(listOf(247), rx.mtuRequests)

        val a = s.bulkTest(params(mtu = 512, frame = 505, total = 10_000))
        assertTrue(a.ok, "${a.failure} ${a.detail}")
        assertEquals(512, a.mtu)
        assertEquals(2, rx.connects)
        assertEquals(listOf(247, 512), rx.mtuRequests)

        // Same request as the live link: no reconnect.
        val b = s.bulkTest(params(mtu = 512, frame = 505, total = 10_000))
        assertTrue(b.ok)
        assertEquals(2, rx.connects)

        // 23 means no request at all.
        val c = s.bulkTest(params(mtu = 23, frame = 16, total = 3_000))
        assertTrue(c.ok, "${c.failure} ${c.detail}")
        assertEquals(23, c.mtu)
        assertEquals(16, c.frame)
        assertEquals(0, rx.mtuRequests.last())

        // A later reconnect of the session asks for the normal MTU again.
        rx.dropLink()
        s.state.first { it !is ConnState.Ready }
        s.awaitReady()
        assertEquals(247, rx.mtuRequests.last())
    }

    // A command the unit never answers, started by the caller; returns its id holder.
    private fun FakeReceiver.holdConsole(): IntArray {
        val id = intArrayOf(-1)
        handler = { op, i, _ -> if (op == Proto.OP_CONSOLE) { id[0] = i; true } else false }
        return id
    }

    private fun FakeReceiver.answer(id: Int) {
        for (stage in 0..2) result(id, stage)
        result(id, 3, 1)
    }

    @Test
    fun aRunWaitsForTheCommandOfTheHistorySyncInsteadOfFailingBusy() = runTest {
        val rx = FakeReceiver(k)
        val held = rx.holdConsole()
        val s = session(rx)
        ready(s)
        val cmd = backgroundScope.async { s.console("status") }
        runCurrent()
        assertTrue(held[0] >= 0)
        val run = backgroundScope.async { s.bulkTest(params(mtu = 512, frame = 505, total = 10_000)) }
        delay(5_000)
        assertFalse(run.isCompleted, "still waiting for the free link")
        assertEquals(0, rx.bulkOps().size)

        rx.answer(held[0])
        assertTrue(cmd.await().ok)
        val r = run.await()
        assertTrue(r.ok, "${r.failure} ${r.detail}")
        assertEquals(512, r.mtu)
    }

    @Test
    fun aRunGivesUpAfterTheIdleWaitWhenTheLinkStaysBusy() = runTest {
        val rx = FakeReceiver(k)
        rx.holdConsole()
        val s = session(rx)
        ready(s)
        backgroundScope.launch { s.command(Cmd(Proto.OP_CONSOLE, timeoutMs = 120_000L) { id -> webasto.protocol.Commands.console(id, "status") }) }
        runCurrent()
        val t = currentTime
        val r = s.bulkTest(params())
        assertEquals(BulkFailure.BUSY, r.failure)
        assertTrue(currentTime - t in 30_000..31_000, "waited ${currentTime - t}")
        assertEquals(0, rx.bulkOps().size)
    }

    @Test
    fun aCancelledRunStillAbortsTheTransferAndGivesBackTheLink() = runTest {
        val rx = FakeReceiver(k).also { it.bulkDeaf = true }
        val s = session(rx)
        ready(s)
        val run = backgroundScope.launch { s.bulkTest(params(window = 1000, total = 50_000, timeoutMs = 30_000)) }
        delay(1_000)
        assertTrue(rx.bulkOpen)
        run.cancelAndJoin()
        val ops = rx.bulkOps()
        assertEquals(2, ops.size)
        assertEquals(Bulk.SUB_ABORT, ops.last()[2].toInt())
        assertFalse(rx.bulkOpen)
        assertFalse(Proto.BULK_UUID in rx.subscribed)
        assertEquals(listOf(true, false), rx.priorities)
        assertFalse(s.busy.value)
        assertTrue(s.console("status").ok)
    }

    @Test
    fun theMtuReconnectNeedsNoRetryOfTheSessionAndLeavesNoneBehind() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        s.start(retry = false)
        s.awaitReady()
        val r = s.bulkTest(params(mtu = 512, frame = 505, total = 10_000))
        assertTrue(r.ok, "${r.failure} ${r.detail}")
        assertEquals(2, rx.connects)

        // A visit-only session ends with its link; the bulk run must not have turned the retry on.
        rx.dropLink()
        delay(60_000)
        assertEquals(2, rx.connects)
        assertFalse(s.state.value is ConnState.Ready)
    }

    @Test
    fun theUnitCanRefuseTheTest() = runTest {
        val rx = FakeReceiver(k).also { it.bulkRefuse = CmdResult.BUSY }
        val s = session(rx)
        ready(s)
        assertEquals(BulkFailure.BUSY, s.bulkTest(params()).failure)
        rx.bulkRefuse = CmdResult.UNSUPPORTED
        assertEquals(BulkFailure.UNSUPPORTED, s.bulkTest(params()).failure)
        // A refusal has nothing to abort.
        assertEquals(2, rx.bulkOps().size)
        assertFalse(s.busy.value)
    }

    @Test
    fun aRunWithoutProgressTimesOutAndClosesTheTransfer() = runTest {
        val rx = FakeReceiver(k).also { it.bulkDeaf = true }
        val s = session(rx)
        ready(s)
        val r = s.bulkTest(params(window = 1000, total = 50_000, timeoutMs = 3_000))
        assertEquals(BulkFailure.TIMEOUT, r.failure)
        val ops = rx.bulkOps()
        assertEquals(2, ops.size)
        assertEquals(Bulk.SUB_ABORT, ops.last()[2].toInt())
        assertFalse(rx.bulkOpen)
        assertFalse(s.busy.value)
    }

    @Test
    fun aWrongChecksumFailsTheRunAndAborts() = runTest {
        val rx = FakeReceiver(k).also { it.bulkBadCrc = true }
        val s = session(rx)
        ready(s)
        val r = s.bulkTest(params())
        assertEquals(BulkFailure.CRC, r.failure)
        assertEquals(BulkCrc.BAD, r.crc)
        assertEquals(Bulk.SUB_ABORT, rx.bulkOps().last()[2].toInt())
        assertFalse(rx.bulkOpen)
    }

    @Test
    fun aLostLinkEndsTheRunAsDisconnected() = runTest {
        val rx = FakeReceiver(k)
        rx.onBulkFrame = { if (it.bulkWrites.size == 10) it.dropLink() }
        val s = session(rx)
        ready(s)
        val r = s.bulkTest(params(total = 100_000, window = 100_000 / 2))
        assertEquals(BulkFailure.DISCONNECTED, r.failure)
    }

    @Test
    fun withoutALinkOrACharacteristicTheRunFailsAtOnce() = runTest {
        val s = session(FakeReceiver(k))
        assertEquals(BulkFailure.NOT_CONNECTED, s.bulkTest(params()).failure)
        val old = FakeReceiver(k).also { it.hasBulk = false }
        val s2 = session(old)
        ready(s2)
        assertEquals(BulkFailure.UNSUPPORTED, s2.bulkTest(params()).failure)
        assertEquals(0, old.bulkOps().size)
    }

    @Test
    fun aSenderAnswersUnsupported() = runTest {
        val rx = FakeReceiver(k, role = Role.SENDER).also { it.bulkRefuse = CmdResult.UNSUPPORTED }
        val s = session(rx)
        ready(s)
        assertEquals(BulkFailure.UNSUPPORTED, s.bulkTest(params()).failure)
    }

    @Test
    fun theQuickMatrixRunsToTheEnd() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        val rs = BulkMatrix.quick().map { s.bulkTest(it.copy(total = 20_000)) }
        assertTrue(rs.all { it.ok }, rs.map { it.failure }.toString())
        assertEquals(listOf(247, 247, 512, 512), rs.map { it.params.mtu })
        assertEquals(listOf(247, 247, 512, 512), rs.map { it.mtu })
        assertEquals(2, rx.connects)
    }
}
