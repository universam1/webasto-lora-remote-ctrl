package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import webasto.protocol.BulkMatrix
import webasto.protocol.BulkParams

@OptIn(ExperimentalCoroutinesApi::class)
class BulkRunnerTest {
    private fun TestScope.runner(lines: MutableList<String>, begins: MutableList<Unit> = mutableListOf()) =
        BulkRunner(backgroundScope, { begins.add(Unit) }, { lines.add(it) })

    private suspend fun BulkRunner.await() = state.first { !it.running }

    private fun TestScope.demo(scenario: DemoScenario = DemoScenario.DEFAULT) =
        FakeSession(backgroundScope, scenario, { 1_700_000_000_000L }, connectMs = 10, stageMs = 10).also { it.start() }

    @Test
    fun everyRunGivesOneLineInTheOrderOfTheMatrix() = runTest {
        val lines = mutableListOf<String>()
        val begins = mutableListOf<Unit>()
        val r = runner(lines, begins)
        val s = demo()
        s.awaitReady()
        assertTrue(r.start(BulkMatrix.quick()) { s })
        val st = r.await()
        assertEquals(1, begins.size)
        assertEquals(4, lines.size)
        assertEquals(4, st.results.size)
        assertTrue(lines.all { it.startsWith("BULKTEST mtu=") && "crc=ok" in it && "err=" !in it })
        assertEquals(listOf(247, 247, 512, 512), st.results.map { it.params.mtu })
        assertNull(st.message)
    }

    @Test
    fun theHoldIsGivenBackWhenTheMatrixEndsFailsOrIsStopped() = runTest {
        val r = runner(mutableListOf())
        val s = demo()
        s.awaitReady()
        var released = 0
        r.start(BulkMatrix.quick(), { released++ }) { s }
        r.await()
        assertEquals(1, released)

        r.start(BulkMatrix.quick(), { released++ }) { null }
        r.await()
        assertEquals(2, released)

        r.start(BulkMatrix.full(), { released++ }) { s }
        r.state.first { it.results.isNotEmpty() }
        r.stop()
        r.await()
        assertEquals(3, released)
    }

    @Test
    fun withoutASessionTheLineSaysSo() = runTest {
        val lines = mutableListOf<String>()
        val r = runner(lines)
        r.start(BulkMatrix.quick()) { null }
        val st = r.await()
        assertEquals(listOf("BULKTEST error=no-session"), lines)
        assertEquals(BulkRunner.NO_SESSION, st.message)
        assertTrue(st.results.isEmpty())
    }

    @Test
    fun aFailedRunIsLoggedAndTheMatrixContinues() = runTest {
        val lines = mutableListOf<String>()
        val r = runner(lines)
        val s = demo(DemoScenario.SENDER)
        s.awaitReady()
        r.start(BulkMatrix.quick()) { s }
        val st = r.await()
        assertEquals(4, lines.size)
        assertTrue(lines.all { "err=unsupported" in it })
        assertNull(st.message)
    }

    @Test
    fun aLostConnectionEndsTheMatrix() = runTest {
        val lines = mutableListOf<String>()
        val r = runner(lines)
        val s = demo()
        s.awaitReady()
        s.stop().join()
        r.start(BulkMatrix.quick()) { s }
        val st = r.await()
        assertEquals(2, lines.size)
        assertTrue("err=not_connected" in lines[0])
        assertEquals(BulkRunner.CONNECTION_LOST, lines[1])
        assertEquals(BulkRunner.CONNECTION_LOST, st.message)
    }

    @Test
    fun aSecondStartWaitsUntilTheMatrixIsOver() = runTest {
        val r = runner(mutableListOf())
        val s = demo()
        s.awaitReady()
        assertTrue(r.start(BulkMatrix.quick()) { s })
        assertFalse(r.start(BulkMatrix.quick()) { s })
        r.await()
        assertTrue(r.start(listOf(BulkParams(247, 240, 4096, true, 0))) { s })
    }

    @Test
    fun stopEndsTheMatrixAfterTheRunningTest() = runTest {
        val lines = mutableListOf<String>()
        val r = runner(lines)
        val s = demo()
        s.awaitReady()
        r.start(BulkMatrix.full()) { s }
        r.state.first { it.results.isNotEmpty() }
        r.stop()
        val st = r.await()
        assertTrue(st.results.size in 1 until BulkMatrix.full().size)

        // A stop before the first run leaves nothing running either.
        r.start(BulkMatrix.full()) { s }
        r.stop()
        assertFalse(r.await().running)
    }

    @Test
    fun theSessionIsAwaitedUntilItIsReady() = runTest {
        val s = demo()
        var calls = 0
        val found = BulkRunner.connected(waitMs = 5_000, pollMs = 100) { calls++; s }
        assertNotNull(found)
        assertTrue(calls >= 1)
        assertNull(BulkRunner.connected(waitMs = 1_000, pollMs = 100) { null })
    }

    @Test
    fun theAdbIntentNeedsADebugBuildAndTheFlag() {
        assertNull(bulkRequest(false, true, true, "full"))
        assertNull(bulkRequest(true, false, false, "full"))
        assertNull(bulkRequest(true, true, false, "full"))
        assertEquals("quick", bulkRequest(true, true, true, null)!!.matrix)
        assertEquals("quick", bulkRequest(true, true, true, "other")!!.matrix)
        assertEquals("full", bulkRequest(true, true, true, "full")!!.matrix)
        assertEquals(BulkMatrix.full(), matrixOf(bulkRequest(true, true, true, "full")!!))
    }

    @Test
    fun theTableRowShowsTheFieldsAndTheReasonOfAFailure() {
        val p = BulkParams(247, 240, 16384, true, 1)
        val ok = webasto.protocol.BulkResult(p, 240, 247, 262144, 20_000, 19_000, 4_000, 2, webasto.protocol.BulkCrc.OK, null)
        assertEquals("247  247   240  16384 H 1   13.1 19000 4000   2 ok", bulkRow(ok))
        assertTrue(bulkRow(webasto.protocol.BulkResult.failed(p, webasto.protocol.BulkFailure.TIMEOUT)).endsWith(" none timeout"))
    }
}
