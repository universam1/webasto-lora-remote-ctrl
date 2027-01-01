package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import webasto.protocol.LightSetting
import webasto.protocol.CmdResult
import webasto.protocol.Proto
import webasto.protocol.Role
import webasto.protocol.Setup
import webasto.protocol.SetupVerdict
import webasto.protocol.Stage
import webasto.protocol.historySamples

@OptIn(ExperimentalCoroutinesApi::class)
class GattSessionTest {
    private val k = ByteArray(32) { (it + 1).toByte() }
    private val base = 1_700_000_000_000L

    private fun TestScope.session(rx: FakeReceiver, key: ByteArray? = k, provisioning: Boolean = false) =
        GattSession("AA:BB:CC:DD:EE:FF", rx, key, backgroundScope, provisioning, { base + currentTime })

    private fun TestScope.states(s: DeviceSession): MutableList<ConnState> {
        val out = mutableListOf<ConnState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { s.state.toList(out) }
        return out
    }

    private suspend fun ready(s: DeviceSession) { s.start(); s.awaitReady() }

    // The link drops; returns once the session is Ready again.
    private suspend fun FakeReceiver.dropAndRecover(s: DeviceSession) {
        dropLink()
        s.state.first { it !is ConnState.Ready }
        s.awaitReady()
    }

    @Test
    fun handshakeReachesReadyWithInfoAndTheFirstStatus() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        val seen = states(s)
        ready(s)
        s.status.first { it != null }

        assertEquals(
            listOf(ConnState.Disconnected(), ConnState.Connecting, ConnState.Authenticating, ConnState.Ready),
            seen,
        )
        assertEquals(Role.RECEIVER, s.role)
        assertEquals("2.15.0", s.info.value!!.fw)
        assertEquals(123_456L, s.status.value!!.status.odometerKm)
        assertEquals(base + currentTime, s.status.value!!.receivedAtMs)
        // History first, Status last: the first Status follows the Status subscription.
        assertEquals(listOf(Proto.AUTH_UUID, Proto.HISTORY_UUID, Proto.RESULT_UUID, Proto.STATUS_UUID), rx.subscribeOrder)
        assertFalse(Proto.LOG_UUID in rx.subscribed)
    }

    @Test
    fun aSenderGetsNoHistorySubscription() = runTest {
        val rx = FakeReceiver(k, role = Role.SENDER)
        val s = session(rx)
        ready(s)
        assertEquals(Role.SENDER, s.role)
        assertEquals(listOf(Proto.AUTH_UUID, Proto.RESULT_UUID, Proto.STATUS_UUID), rx.subscribeOrder)
        val h = s.history(0).toList()
        assertEquals(DownloadFailure.UNSUPPORTED, (h.single() as HistoryEvent.Failed).failure)
        assertEquals(DownloadFailure.UNSUPPORTED, (s.trips() as TripsResult.Failed).failure)
    }

    @Test
    fun theStatusOfALightIsNotReadAsAHeaterStatus() = runTest {
        // Version 1 and 53 bytes like a heater status: only the role tells them apart.
        val rx = FakeReceiver(k, role = Role.LIGHT).also {
            it.statusBytes = { ByteArray(53).also { b -> b[0] = 1; b[1] = 1; b[2] = 100; b[12] = 28 } }
        }
        val s = session(rx)
        ready(s)
        val light = s.light.first { it != null }!!
        assertTrue(light.on)
        assertEquals(100, light.level)
        assertEquals(28, light[LightSetting.GAMMA])
        assertEquals(null, s.status.value)
    }

    private fun TestScope.pairing(rx: FakeReceiver) =
        GattSession("AA:BB:CC:DD:EE:FF", rx, null, backgroundScope, provisioning = true, keyExchange = true, clock = { base + currentTime })

    @Test
    fun theKeyExchangeLeadsToAnAuthenticatedSetupConnection() = runTest {
        val rx = FakeReceiver(k, role = Role.LIGHT).also { it.pairingOpen = true }
        val s = pairing(rx)
        s.start(retry = false)
        assertEquals(Role.LIGHT, s.awaitReady().role)
        assertFalse(Proto.STATUS_UUID in rx.subscribed)
    }

    @Test
    fun aClosedSetupWindowFailsTheKeyExchange() = runTest {
        val s = pairing(FakeReceiver(k, role = Role.LIGHT))
        s.start(retry = false)
        val f = s.state.first { it is ConnState.Failed } as ConnState.Failed
        assertEquals(FailReason.WRONG_PASSPHRASE, f.reason)
        assertEquals(Texts.PAIR_CLOSED, f.message)
    }

    @Test
    fun anMtuTooSmallForTheDeviceKeyIsReported() = runTest {
        val rx = FakeReceiver(k, role = Role.LIGHT).also { it.pairingOpen = true; it.grantedMtu = 68 }
        val s = pairing(rx)
        s.start(retry = false)
        val f = s.state.first { it is ConnState.Failed } as ConnState.Failed
        assertEquals("MTU 68 zu klein", f.message)
    }

    @Test
    fun aWrongPassphraseFailsAtOnceAndIsNeverRetried() = runTest {
        val rx = FakeReceiver(ByteArray(32) { 9 })
        val s = session(rx)
        s.start(retry = true)
        val f = s.state.first { it is ConnState.Failed } as ConnState.Failed
        assertEquals(FailReason.WRONG_PASSPHRASE, f.reason)
        advanceTimeBy(120_000)
        assertEquals(1, rx.connects)
    }

    @Test
    fun aRejectedProofIsAWrongPassphraseToo() = runTest {
        val rx = FakeReceiver(k).also { it.rejectProof = true }
        val s = session(rx)
        s.start()
        assertEquals(FailReason.WRONG_PASSPHRASE, (s.state.first { it is ConnState.Failed } as ConnState.Failed).reason)
        advanceTimeBy(60_000)
        assertEquals(1, rx.connects)
    }

    @Test
    fun aMissingKeyFailsWithoutConnecting() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx, key = null)
        s.start()
        val f = s.state.first { it is ConnState.Failed } as ConnState.Failed
        assertEquals(FailReason.WRONG_PASSPHRASE, f.reason)
        assertEquals(Texts.KEY_MISSING, f.message)
        assertEquals(0, rx.connects)
    }

    @Test
    fun anIncompatibleProfileStopsWithoutRetry() = runTest {
        val rx = FakeReceiver(k, profile = 1)
        val s = session(rx)
        s.start()
        assertEquals(FailReason.INCOMPATIBLE_FIRMWARE, (s.state.first { it is ConnState.Failed } as ConnState.Failed).reason)
        advanceTimeBy(120_000)
        assertEquals(1, rx.connects)
        assertTrue(rx.disconnects >= 1)
    }

    @Test
    fun aMissingAuthCharacteristicIsIncompatible() = runTest {
        val rx = FakeReceiver(k, hasAuth = false)
        val s = session(rx)
        s.start()
        assertEquals(FailReason.INCOMPATIBLE_FIRMWARE, (s.state.first { it is ConnState.Failed } as ConnState.Failed).reason)
    }

    @Test
    fun aSilentHandshakeTimesOutAfterFourSeconds() = runTest {
        val rx = FakeReceiver(k).also { it.silentAuth = true }
        val s = session(rx)
        s.start(retry = false)
        val f = s.state.first { it is ConnState.Failed } as ConnState.Failed
        assertEquals(FailReason.TIMEOUT, f.reason)
        assertEquals(4000L, currentTime)
    }

    @Test
    fun aCommandReportsEveryStageAndTheFinalResult() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        val stages = mutableListOf<Int>()
        val o = s.command(Cmd.heat()) { stages.add(it.stage) }
        assertTrue(o.ok)
        assertEquals(listOf(Stage.QUEUED, Stage.SENT, Stage.ACKED, Stage.DONE), stages)
        assertEquals(CmdResult.OK, o.resultCode)
        assertEquals(listOf(Proto.OP_HEAT, 1), rx.received.single().take(2).map { it.toInt() })

        val o2 = s.command(Cmd.climateSet(21, 300))
        assertTrue(o2.ok)
        // ids count up; ClimateSet carries target and duration
        assertEquals(listOf(Proto.OP_CLIMATE_SET, 2, 21, 300 and 255, 300 shr 8), rx.received[1].map { it.toInt() and 0xFF })
        assertEquals(3, s.nextCmdId())
    }

    @Test
    fun theCommandIdWrapsAndNeverUsesZero() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        repeat(256) { s.command(Cmd.query()) }
        assertEquals(1, rx.received.last()[1].toInt() and 0xFF)
        assertTrue(rx.received.all { (it[1].toInt() and 0xFF) != 0 })
    }

    @Test
    fun aSecondCommandWhileOneRunsIsBusy() = runTest {
        val rx = FakeReceiver(k).also { it.silentOps.add(Proto.OP_HEAT) }
        val s = session(rx)
        ready(s)
        val first = async { s.command(Cmd.heat()) }
        runCurrent()
        assertTrue(s.busy.value)
        assertEquals(CommandFailure.BUSY, s.command(Cmd.stop()).failure)
        val r = first.await()
        assertEquals(CommandFailure.TIMEOUT, r.failure)
        assertEquals(25_000L, currentTime)
        assertFalse(s.busy.value)
        assertTrue(s.command(Cmd.stop()).ok)
    }

    @Test
    fun aFailedStageCarriesTheDeviceCode() = runTest {
        val rx = FakeReceiver(k)
        rx.handler = { _, id, _ -> rx.result(id, Stage.QUEUED); rx.result(id, Stage.FAILED, CmdResult.UNSUPPORTED); true }
        val s = session(rx)
        ready(s)
        val o = s.command(Cmd.climateSet(21, 5))
        assertFalse(o.ok)
        assertEquals(CommandFailure.DEVICE, o.failure)
        assertEquals(CmdResult.UNSUPPORTED, o.deviceCode())
        assertEquals(Stage.FAILED, o.result!!.stage)
    }

    @Test
    fun aLinkDropFinishesTheRunningCommand() = runTest {
        val rx = FakeReceiver(k).also { it.silentOps.add(Proto.OP_HEAT) }
        val s = session(rx)
        s.start(retry = false)
        s.awaitReady()
        val c = async { s.command(Cmd.heat()) }
        runCurrent()
        rx.dropLink()
        assertEquals(CommandFailure.DISCONNECTED, c.await().failure)
        assertEquals(ConnState.Disconnected(), s.state.value)
    }

    @Test
    fun commandsWithoutALinkAreNotConnected() = runTest {
        val s = session(FakeReceiver(k))
        assertEquals(CommandFailure.NOT_CONNECTED, s.command(Cmd.heat()).failure)
    }

    @Test
    fun anUnreadableFrameOfTheWrongCharacteristicIsDropped() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        s.status.first { it != null }
        // A Result sealed for the Status characteristic fails the tag check and changes nothing.
        val before = s.status.value
        rx.notifyRaw(Proto.STATUS_UUID, ByteArray(40))
        runCurrent()
        assertTrue(before === s.status.value)
        assertTrue(s.command(Cmd.query()).ok)
    }

    @Test
    fun theHistoryDownloadReportsProgressAndEndsWithTheDownload() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        val events = s.history(0).toList()
        val done = events.last() as HistoryEvent.Done
        val progress = events.filterIsInstance<HistoryEvent.Progress>()
        assertEquals(40, done.download.records.size)
        assertEquals(40, progress.last().records)
        assertTrue(progress.all { it.total == 40 })
        assertEquals(listOf(15, 30, 40), progress.map { it.records }.drop(1))
        assertEquals(40, historySamples(done.download).size)
        assertEquals(base + currentTime, done.download.recvAtMs)
        assertEquals(listOf(Proto.OP_HISTORY_GET), rx.ops())
        assertFalse(s.busy.value)
    }

    @Test
    fun aBrokenDownloadIsRetriedOnce() = runTest {
        val rx = FakeReceiver(k)
        var n = 0
        rx.historyFrames = { id -> TestFrames.history(id, 40, 15, gapAt = if (n++ == 0) 2 else -1) }
        val s = session(rx)
        ready(s)
        val events = s.history(0).toList()
        assertIs<HistoryEvent.Done>(events.last())
        assertEquals(2, rx.ops().count { it == Proto.OP_HISTORY_GET })
    }

    @Test
    fun aDownloadThatKeepsFailingGivesUpAfterTheSecondTry() = runTest {
        val rx = FakeReceiver(k)
        rx.historyFrames = { id -> TestFrames.history(id, 40, 15, gapAt = 2) }
        val s = session(rx)
        ready(s)
        val f = s.history(0).toList().last() as HistoryEvent.Failed
        assertEquals(DownloadFailure.DATA, f.failure)
        assertEquals("packet missing", f.message)
        assertEquals(2, rx.ops().count { it == Proto.OP_HISTORY_GET })
    }

    @Test
    fun anAnswerOfTheUnitEndsTheDownloadWithoutRetry() = runTest {
        val rx = FakeReceiver(k)
        rx.handler = { op, id, _ ->
            if (op == Proto.OP_HISTORY_GET) { rx.result(id, Stage.FAILED, CmdResult.LOW_MEMORY); true } else false
        }
        val s = session(rx)
        ready(s)
        val f = s.history(0).toList().last() as HistoryEvent.Failed
        assertTrue(f.final)
        assertEquals(CmdResult.LOW_MEMORY, f.code)
        assertEquals(1, rx.ops().count { it == Proto.OP_HISTORY_GET })
    }

    @Test
    fun aSilentDownloadTimesOutAndIsRetriedOnce() = runTest {
        val rx = FakeReceiver(k).also { it.silentOps.add(Proto.OP_HISTORY_GET) }
        val s = session(rx)
        ready(s)
        val f = s.history(0).toList().last() as HistoryEvent.Failed
        assertEquals(DownloadFailure.TIMEOUT, f.failure)
        assertFalse(f.final)
        assertEquals(2, rx.ops().count { it == Proto.OP_HISTORY_GET })
        assertEquals(50_000L, currentTime)
    }

    @Test
    fun theTripListIsReadInOrder() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        val r = s.trips() as TripsResult.Ok
        assertEquals(listOf(1L, 2L, 3L), r.trips.map { it.id })
        assertEquals(listOf(1000, 1010, 1020), r.trips.map { it.startKm })
        assertEquals(listOf(Proto.OP_TRIPS_GET), rx.ops())
    }

    @Test
    fun theEndOfTheTripListMayComeBeforeTheFinalResult() = runTest {
        val rx = FakeReceiver(k)
        rx.handler = { op, id, _ ->
            if (op == Proto.OP_TRIPS_GET) {
                rx.result(id, Stage.QUEUED)
                rx.tripFrames(id).forEach { rx.notifySealed(Proto.CHR_HISTORY, Proto.HISTORY_UUID, it) }
                rx.result(id, Stage.DONE, CmdResult.OK)
                true
            } else false
        }
        val s = session(rx)
        ready(s)
        assertEquals(3, (s.trips() as TripsResult.Ok).trips.size)
        assertFalse(s.busy.value)
    }

    @Test
    fun busyTripsAreRetriedOnceAfterOneAndAHalfSeconds() = runTest {
        val rx = FakeReceiver(k)
        var busyLeft = 1
        rx.handler = { op, id, _ ->
            if (op == Proto.OP_TRIPS_GET && busyLeft-- > 0) { rx.result(id, Stage.FAILED, CmdResult.BUSY); true } else false
        }
        val s = session(rx)
        ready(s)
        val t0 = currentTime
        assertIs<TripsResult.Ok>(s.trips())
        assertEquals(1500L, currentTime - t0)

        busyLeft = 5 // busy twice in a row: one retry, then the failure
        val f = s.trips(retryBusy = true) as TripsResult.Failed
        assertEquals(DownloadFailure.BUSY, f.failure)
        assertEquals(4, rx.ops().count { it == Proto.OP_TRIPS_GET })
    }

    @Test
    fun oldFirmwareAnswersUnsupportedForTrips() = runTest {
        val rx = FakeReceiver(k)
        rx.handler = { op, id, _ -> if (op == Proto.OP_TRIPS_GET) { rx.result(id, Stage.FAILED, CmdResult.UNSUPPORTED); true } else false }
        val s = session(rx)
        ready(s)
        assertEquals(DownloadFailure.UNSUPPORTED, (s.trips() as TripsResult.Failed).failure)
    }

    @Test
    fun aDownloadIsRefusedWhileACommandRuns() = runTest {
        val rx = FakeReceiver(k).also { it.silentOps.add(Proto.OP_HEAT) }
        val s = session(rx)
        ready(s)
        val c = async { s.command(Cmd.heat()) }
        runCurrent()
        assertEquals(DownloadFailure.BUSY, (s.trips(retryBusy = false) as TripsResult.Failed).failure)
        c.await()
    }

    @Test
    fun consoleLinesArriveOnlyWhileTheLogRuns() = runTest {
        val rx = FakeReceiver(k)
        rx.handler = { op, id, args ->
            if (op == Proto.OP_CONSOLE) {
                rx.result(id, Stage.DONE, CmdResult.OK)
                // two lines in one notification and half of a third
                rx.log("[can] ${String(args)}\n[heater] ok\n[par")
                rx.log("tial] end\n")
                true
            } else false
        }
        val s = session(rx)
        ready(s)
        val lines = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { s.logLines.toList(lines) }

        assertTrue(s.logStart())
        assertTrue(Proto.LOG_UUID in rx.subscribed)
        assertTrue(s.console("  CAN   wake ").ok)
        runCurrent()
        assertEquals(listOf("[can] can wake", "[heater] ok", "[partial] end"), lines)
        assertEquals(lines, s.logSnapshot())

        s.logStop()
        assertFalse(Proto.LOG_UUID in rx.subscribed)
    }

    @Test
    fun aConsoleLineOutsideTheAllowListIsRefusedBeforeSending() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        assertEquals(CommandFailure.REFUSED, s.console("reboot").failure)
        assertTrue(rx.received.isEmpty())
        assertTrue(s.console("status").ok)
    }

    @Test
    fun setTimeSendsTheEpochSeconds() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        assertTrue(s.setTime(1_700_000_123L).ok)
        val f = rx.received.single()
        assertEquals(Proto.OP_TIME_SET, f[0].toInt())
        val e = (0 until 4).sumOf { (f[2 + it].toLong() and 0xFF) shl (8 * it) }
        assertEquals(1_700_000_123L, e)
    }

    @Test
    fun theBackOffIsOneTwoFourEightFifteenAndAConnectResetsIt() = runTest {
        val rx = FakeReceiver(k).also { it.connectFailures = 6 }
        val s = session(rx)
        val seen = states(s)
        s.start()
        s.awaitReady()
        val waits = seen.filterIsInstance<ConnState.Disconnected>().mapNotNull { it.retryInS }
        assertEquals(listOf(1, 2, 4, 8, 15, 15), waits)
        assertEquals(45_000L, currentTime)
        assertEquals(7, rx.connects)

        // The counter starts over after the success: a drop waits one second again.
        val t = currentTime
        rx.dropAndRecover(s)
        assertEquals(1000L, currentTime - t)
        assertEquals(8, rx.connects)
    }

    @Test
    fun theSessionGivesUpAfterEightRetries() = runTest {
        val rx = FakeReceiver(k).also { it.connectFailures = 1000 }
        val s = session(rx)
        s.start()
        val f = s.state.first { it is ConnState.Failed } as ConnState.Failed
        assertEquals(FailReason.OTHER, f.reason)
        assertEquals(9, rx.connects)
        assertEquals(75_000L, currentTime)
        advanceTimeBy(600_000)
        assertEquals(9, rx.connects)
        // Starting again begins a new round.
        rx.connectFailures = 0
        s.start()
        s.awaitReady()
    }

    @Test
    fun withoutRetryAFailedConnectEndsAtOnce() = runTest {
        val rx = FakeReceiver(k).also { it.connectFailures = 1000 }
        val s = session(rx)
        s.start(retry = false)
        assertIs<ConnState.Failed>(s.state.first { it is ConnState.Failed })
        assertEquals(1, rx.connects)
        assertEquals(0L, currentTime)
    }

    @Test
    fun withoutRetryALinkDropEndsInDisconnected() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        s.start(retry = false)
        s.awaitReady()
        rx.dropLink()
        runCurrent()
        assertEquals(ConnState.Disconnected(), s.state.value)
        advanceTimeBy(60_000)
        assertEquals(1, rx.connects)
    }

    @Test
    fun startOnARunningSessionOnlyTurnsRetryOn() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        s.start(retry = false)
        s.start(retry = true)
        s.awaitReady()
        rx.dropAndRecover(s)
        assertEquals(2, rx.connects)
    }

    @Test
    fun aUserStopDoesNotReconnectAndKeepsTheLastStatus() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        s.status.first { it != null }
        s.stop().join()
        assertEquals(ConnState.Disconnected(), s.state.value)
        assertTrue(rx.disconnects >= 1)
        advanceTimeBy(300_000)
        assertEquals(1, rx.connects)
        assertEquals(123_456L, s.status.value!!.status.odometerKm)
        // and it can connect again
        s.start()
        s.awaitReady()
        assertEquals(2, rx.connects)
    }

    @Test
    fun aStopDuringTheBackOffCancelsTheRetry() = runTest {
        val rx = FakeReceiver(k).also { it.connectFailures = 1000 }
        val s = session(rx)
        s.start()
        s.state.first { it is ConnState.Disconnected && it.retryInS != null }
        s.stop().join()
        advanceTimeBy(300_000)
        assertEquals(1, rx.connects)
    }

    @Test
    fun setupFramesGetOneVerdictEach() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        val frames = Setup.clearFrames(s.nextCmdId())
        val o = s.setup(frames)
        assertTrue(o.ok)
        assertEquals(listOf(Proto.OP_PROV_CLEAR, Proto.OP_PROV_COMMIT), rx.ops())
        assertEquals(listOf(1, 2), rx.received.map { it[1].toInt() })
        assertEquals(3, s.nextCmdId())
    }

    @Test
    fun setupStopsAtTheFirstRefusalAndReportsIt() = runTest {
        val rx = FakeReceiver(k)
        rx.handler = { op, id, _ -> if (op == Proto.OP_PROV_CLEAR) { rx.result(id, Stage.FAILED, CmdResult.BUSY); true } else false }
        val s = session(rx)
        ready(s)
        val o = s.setup(Setup.clearFrames(s.nextCmdId()))
        assertFalse(o.ok)
        assertEquals(listOf(SetupVerdict.BUSY), o.verdicts)
        assertEquals(1, rx.received.size)
    }

    @Test
    fun aLinkDropAfterTheCommitIsAnUnconfirmedCommit() = runTest {
        val rx = FakeReceiver(k)
        rx.handler = { op, id, _ ->
            if (op == Proto.OP_PROV_COMMIT) { rx.dropLink(); true } else { rx.result(id, Stage.DONE, CmdResult.OK); true }
        }
        val s = session(rx)
        ready(s)
        val o = s.setup(listOf(Setup.buildCommit(s.nextCmdId())))
        assertEquals(listOf(SetupVerdict.NO_ANSWER), o.verdicts)
        assertTrue(o.unconfirmedCommit)
        // the normal reconnect runs
        s.state.first { it !is ConnState.Ready }
        s.awaitReady()
        assertEquals(2, rx.connects)
    }

    @Test
    fun aSetupConnectionSubscribesOnlyTheResult() = runTest {
        val kp = ByteArray(32) { 7 }
        val rx = FakeReceiver(kp)
        val s = session(rx, key = kp, provisioning = true)
        s.start(retry = false)
        s.awaitReady()
        assertEquals(listOf(Proto.AUTH_UUID, Proto.RESULT_UUID), rx.subscribeOrder)
        assertNull(s.status.value)
        assertTrue(s.setup(Setup.clearFrames(s.nextCmdId())).ok)
    }

    @Test
    fun aClosedSessionEndsTheLinkAndDoesNotStartAgain() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        s.close().join()
        assertEquals(ConnState.Disconnected(), s.state.value)
        s.start()
        runCurrent()
        assertEquals(1, rx.connects)
    }

    // ---- download stream, restart, timeouts ----

    @Test
    fun commandsAreBusyWhileADownloadStreamIsOpen() = runTest {
        val rx = FakeReceiver(k)
        var rest: List<ByteArray> = emptyList()
        rx.handler = { op, id, _ ->
            if (op == Proto.OP_HISTORY_GET) {
                // the header and the final result, then the unit goes quiet; the rest of the stream follows later
                val frames = rx.historyFrames(id)
                rx.result(id, 0)
                rx.notifySealed(Proto.CHR_HISTORY, Proto.HISTORY_UUID, frames.first())
                rx.result(id, 3, 1)
                rest = frames.drop(1)
                true
            } else false
        }
        val s = session(rx)
        ready(s)
        val d = async { s.history(0).toList() }
        runCurrent()
        assertEquals(listOf(Proto.OP_HISTORY_GET), rx.ops())

        assertEquals(CommandFailure.BUSY, s.setTime(1_700_000_000L).failure)
        assertEquals(CommandFailure.BUSY, s.command(Cmd.heat()).failure)
        assertEquals(DownloadFailure.BUSY, (s.trips(retryBusy = false) as TripsResult.Failed).failure)
        assertEquals(SetupVerdict.BUSY, s.setup(Setup.clearFrames(s.nextCmdId())).verdicts.single())
        assertEquals(listOf(Proto.OP_HISTORY_GET), rx.ops(), "nothing was sent into the stream")

        rest.forEach { rx.notifySealed(Proto.CHR_HISTORY, Proto.HISTORY_UUID, it) }
        assertIs<HistoryEvent.Done>(d.await().last())
        assertTrue(s.setTime(1_700_000_000L).ok, "free again after the stream")
    }

    @Test
    fun aSlowDownloadBeyondTheCommandTimeoutIsNotAborted() = runTest {
        val rx = FakeReceiver(k)
        rx.historyFrames = { id -> TestFrames.history(id, 40, 5) }
        rx.handler = { op, id, _ ->
            if (op == Proto.OP_HISTORY_GET) {
                rx.result(id, 0)
                // 10 frames, 4 s apart: 40 s in all, the final result after the end marker
                backgroundScope.launch {
                    for (f in rx.historyFrames(id)) { delay(4000); rx.notifySealed(Proto.CHR_HISTORY, Proto.HISTORY_UUID, f) }
                    rx.result(id, 3, 1)
                }
                true
            } else false
        }
        val s = session(rx)
        ready(s)
        val t0 = currentTime
        val done = s.history(0).toList().last() as HistoryEvent.Done
        assertEquals(40, done.download.records.size)
        assertEquals(40_000L, currentTime - t0)
        assertEquals(1, rx.ops().count { it == Proto.OP_HISTORY_GET }, "no retry")
        assertFalse(s.busy.value)
    }

    @Test
    fun aDownloadThatNeverEndsIsCutAfterTheOverallCap() = runTest {
        val rx = FakeReceiver(k)
        var stream: kotlinx.coroutines.Job? = null
        var requests = 0
        rx.handler = { op, id, _ ->
            if (op == Proto.OP_HISTORY_GET) {
                stream?.cancel()
                if (requests++ == 0) {
                    rx.result(id, 0)
                    // one chunk every 5 s for 510 s: never idle for 6 s, never finished
                    stream = backgroundScope.launch {
                        for (f in TestFrames.history(id, 100, 1)) { delay(5000); rx.notifySealed(Proto.CHR_HISTORY, Proto.HISTORY_UUID, f) }
                    }
                }
                true
            } else false
        }
        val s = session(rx)
        ready(s)
        val t0 = currentTime
        val f = s.history(0).toList().last() as HistoryEvent.Failed
        assertEquals(DownloadFailure.TIMEOUT, f.failure)
        // first try: 180 s cap; the retry gets no answer: 25 s
        assertEquals(205_000L, currentTime - t0)
        assertEquals(2, rx.ops().count { it == Proto.OP_HISTORY_GET })
    }

    @Test
    fun aStartWithRetryDuringTheEndOfAFailedRunStartsANewRun() = runTest {
        val rx = FakeReceiver(k).also { it.connectFailures = 1 }
        val s = session(rx)
        var restarted = false
        // The observer runs inside the state change, while the old run is still returning.
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            s.state.collect { if (it is ConnState.Failed && !restarted) { restarted = true; s.start(retry = true) } }
        }
        s.start(retry = false)
        s.awaitReady()
        assertEquals(2, rx.connects)
    }

    @Test
    fun aStartWithRetryDuringTheEndOfARunAfterALinkLossStartsANewRun() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        var restarted = false
        s.start(retry = false)
        s.awaitReady()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            s.state.collect { if (it is ConnState.Disconnected && !restarted) { restarted = true; s.start(retry = true) } }
        }
        rx.dropLink()
        runCurrent()
        s.awaitReady()
        assertEquals(2, rx.connects)
    }

    @Test
    fun aVisitStartingASessionInBackOffConnectsAtOnceAndKeepsTheRetry() = runTest {
        val rx = FakeReceiver(k).also { it.connectFailures = 1 }
        val s = session(rx)
        s.start(retry = true)
        s.state.first { it is ConnState.Disconnected && it.retryInS == 1 }
        val t = currentTime
        s.start(retry = false)
        s.awaitReady()
        assertEquals(t, currentTime, "the one second wait was cut")
        assertEquals(2, rx.connects)
        // the screen's retry is still on
        rx.dropAndRecover(s)
        assertEquals(3, rx.connects)
    }

    @Test
    fun theRideHoldKeepsReconnectingBeyondTheEightAttemptsEvenForARunWithoutRetry() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        s.start(retry = false)
        s.awaitReady()
        s.keepReconnecting(true)
        rx.connectFailures = 1000
        rx.dropLink()
        advanceTimeBy(600_000)
        assertTrue(rx.connects > 9, "connects: ${rx.connects}")
        assertTrue(s.state.value !is ConnState.Failed, "${s.state.value}")
        rx.connectFailures = 0
        s.awaitReady()
        assertTrue(s.state.value is ConnState.Ready)
    }

    @Test
    fun turningTheRideHoldOffGivesBackTheRetrySettingOfTheRun() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        s.start(retry = false)
        s.awaitReady()
        s.keepReconnecting(true)
        rx.dropAndRecover(s)
        assertEquals(2, rx.connects)
        s.keepReconnecting(false)
        rx.dropLink()
        runCurrent()
        assertEquals(ConnState.Disconnected(), s.state.value)
        advanceTimeBy(60_000)
        assertEquals(2, rx.connects)
    }

    @Test
    fun theRideHoldDoesNotTurnOffTheRetryOfAScreen() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        s.start(retry = true)
        s.awaitReady()
        s.keepReconnecting(true)
        s.keepReconnecting(false)
        rx.dropAndRecover(s)
        assertEquals(2, rx.connects)
    }

    @Test
    fun theRideHoldStartsARunThatEndedWithoutRetryAgain() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        s.start(retry = false)
        s.awaitReady()
        rx.dropLink()
        runCurrent()
        assertEquals(ConnState.Disconnected(), s.state.value)
        s.keepReconnecting(true)
        s.awaitReady()
        assertEquals(2, rx.connects)
        // the run keeps the retry it had: without the hold the next drop ends it
        s.keepReconnecting(false)
        rx.dropLink()
        runCurrent()
        assertEquals(ConnState.Disconnected(), s.state.value)
        advanceTimeBy(60_000)
        assertEquals(2, rx.connects)
    }

    @Test
    fun theRideHoldDoesNotUndoAUserStop() = runTest {
        val rx = FakeReceiver(k)
        val s = session(rx)
        ready(s)
        s.stop().join()
        s.keepReconnecting(true)
        advanceTimeBy(60_000)
        assertEquals(1, rx.connects)
        assertEquals(ConnState.Disconnected(), s.state.value)
    }

    @Test
    fun aFatalFailureStillEndsTheRunUnderTheRideHold() = runTest {
        val rx = FakeReceiver(ByteArray(32) { 9 })
        val s = session(rx)
        s.start(retry = false)
        s.keepReconnecting(true)
        val f = s.state.first { it is ConnState.Failed } as ConnState.Failed
        assertEquals(FailReason.WRONG_PASSPHRASE, f.reason)
        advanceTimeBy(60_000)
        assertEquals(1, rx.connects)
    }
}
