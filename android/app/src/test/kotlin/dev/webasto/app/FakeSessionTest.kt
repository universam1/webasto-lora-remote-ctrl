package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import webasto.protocol.ClimateState
import webasto.protocol.ErrorCode
import webasto.protocol.Phase
import webasto.protocol.Role
import webasto.protocol.historySamples

@OptIn(ExperimentalCoroutinesApi::class)
class FakeSessionTest {
    private val base = 1_700_000_000_000L

    private fun TestScope.fake(s: DemoScenario) = FakeSession(backgroundScope, s, { base + currentTime })

    private suspend fun ready(f: FakeSession): StatusSample {
        f.start()
        f.awaitReady()
        return f.status.first { it != null }!!
    }

    @Test
    fun theDefaultScenarioIsAParkedReceiverWithSolarAndLiveValues() = runTest {
        val f = fake(DemoScenario.DEFAULT)
        assertEquals(ConnState.Disconnected(), f.state.value)
        val s = ready(f)
        assertEquals(Role.RECEIVER, f.role)
        assertEquals("demo", f.info.value!!.fw)
        assertEquals(base + 900, s.receivedAtMs)
        assertFalse(s.status.ignitionOn)
        assertEquals(false, s.status.engineRunning)
        assertTrue(s.status.hasSolar)
        assertEquals(48213L, s.status.odometerKm)
        assertEquals(10, s.status.txDbm)
        assertEquals(true, s.status.txAuto)
        assertTrue(s.status.interior!! in 0.0..30.0)

        // the status is renewed every two seconds
        advanceTimeBy(2100)
        assertEquals(base + 900 + 2000, f.status.value!!.receivedAtMs)
    }

    @Test
    fun heatStartsInsideAHeatingRun() = runTest {
        val s = ready(fake(DemoScenario.HEAT)).status
        assertEquals(Phase.HEATING, s.phase)
        assertTrue(s.powerW > 500, "power ${s.powerW}")
        assertTrue(s.coolant!! > 40.0)
        assertTrue(s.climateActive)
        assertEquals(ClimateState.HEATER_RUNNING, s.climateStatus)
        assertFalse(s.auxRunning)
    }

    @Test
    fun ventStartsInTheVentilationPhase() = runTest {
        val s = ready(fake(DemoScenario.VENT)).status
        assertEquals(Phase.VENTILATING, s.phase)
        assertEquals(0, s.powerW)
    }

    @Test
    fun errShowsTheOverheatError() = runTest {
        val s = ready(fake(DemoScenario.ERR)).status
        assertEquals(Phase.ERROR, s.phase)
        assertEquals(ErrorCode.OVERHEAT, s.errorCode)
        assertTrue(s.errorStored)
    }

    @Test
    fun nosensorHasNoInterior() = runTest {
        val s = ready(fake(DemoScenario.NOSENSOR)).status
        assertFalse(s.interiorValid)
        assertNull(s.interior)
    }

    @Test
    fun staleMarksTheBusAsleepAndTheDataAssumed() = runTest {
        val s = ready(fake(DemoScenario.STALE)).status
        assertTrue(s.stale)
        assertTrue(s.assumed)
        assertFalse(s.busAwake)
    }

    @Test
    fun senderIsASenderWithoutVehicleRowsSolarOrHistory() = runTest {
        val f = fake(DemoScenario.SENDER)
        val s = ready(f).status
        assertEquals(Role.SENDER, f.role)
        assertNull(s.rpm)
        assertNull(s.speedKmh)
        assertNull(s.fuelLevelL)
        assertNull(s.gear)
        assertNull(s.engineCoolant)
        assertFalse(s.hasSolar)
        assertEquals(-71, s.rssi)
        assertEquals(DownloadFailure.UNSUPPORTED, (f.history(0).toList().single() as HistoryEvent.Failed).failure)
        assertEquals(DownloadFailure.UNSUPPORTED, (f.trips() as TripsResult.Failed).failure)
        assertFalse(f.logStart())
    }

    @Test
    fun auxIsTheVehicleHeatingWhileDriving() = runTest {
        val s = ready(fake(DemoScenario.AUX)).status
        assertEquals(Phase.HEATING, s.phase)
        assertTrue(s.auxRunning)
        assertTrue(s.ignitionOn)
        assertEquals(true, s.engineRunning)
        assertEquals(1800, s.rpm)
        assertEquals(25.0, s.speedKmh)
        assertEquals(2, s.gear)
        assertEquals(true, s.lowBeam)
        assertEquals(true, s.cabinBlowerOn)
    }

    @Test
    fun theScenarioKeysMatchThePwa() {
        assertEquals(DemoScenario.AUX, DemoScenario.of("aux"))
        assertEquals(DemoScenario.DEFAULT, DemoScenario.of(null))
        assertEquals(DemoScenario.DEFAULT, DemoScenario.of("nonsense"))
        assertEquals(
            listOf("", "heat", "vent", "err", "nosensor", "stale", "sender", "aux"),
            DemoScenario.entries.map { it.key },
        )
    }

    @Test
    fun theStatusChangesWhileTheHeaterRuns() = runTest {
        val f = fake(DemoScenario.HEAT)
        val first = ready(f).status
        advanceTimeBy(5 * 60_000L)
        val later = f.status.value!!.status
        assertNotEquals(first.fuelUsedMl, later.fuelUsedMl)
        assertTrue(f.status.value!!.receivedAtMs > base + 4 * 60_000L)
    }

    @Test
    fun heatAndStopCommandsShowTheirStagesAndChangeThePhase() = runTest {
        val f = fake(DemoScenario.DEFAULT)
        ready(f)
        assertEquals(Phase.OFF, f.status.value!!.status.phase)

        val stages = mutableListOf<Int>()
        val o = f.command(Cmd.heat()) { stages.add(it.stage) }
        assertTrue(o.ok)
        assertEquals(listOf(0, 1, 2, 3), stages)
        assertEquals(Phase.HEATING, f.status.value!!.status.phase)
        assertEquals(2, f.status.value!!.status.lastCmdId)
        assertEquals(3, f.nextCmdId())

        assertTrue(f.command(Cmd.stop()).ok)
        assertEquals(Phase.RUN_ON, f.status.value!!.status.phase)
    }

    @Test
    fun oneCommandAtATime() = runTest {
        val f = fake(DemoScenario.DEFAULT)
        ready(f)
        val first = async { f.command(Cmd.query()) }
        runCurrent()
        assertTrue(f.busy.value)
        assertEquals(CommandFailure.BUSY, f.command(Cmd.heat()).failure)
        assertTrue(first.await().ok)
        assertFalse(f.busy.value)
    }

    @Test
    fun climateAndTxPowerCommandsShowInTheStatus() = runTest {
        val f = fake(DemoScenario.DEFAULT)
        ready(f)
        f.command(Cmd.climateSet(19, 120))
        val s = f.status.value!!.status
        assertTrue(s.climateActive)
        assertEquals(19, s.targetC)
        assertEquals(120, s.durationMin)
        f.command(Cmd.climateOff())
        assertFalse(f.status.value!!.status.climateActive)
        f.command(Cmd.txPower(20))
        assertEquals(20, f.status.value!!.status.txDbm)
        assertEquals(false, f.status.value!!.status.txAuto)
        f.command(Cmd.txPowerAuto())
        assertEquals(true, f.status.value!!.status.txAuto)
    }

    @Test
    fun theCannedHistoryFillsChartsForThreeHours() = runTest {
        val f = fake(DemoScenario.HEAT)
        ready(f)
        val events = f.history(0).toList()
        val done = events.last() as HistoryEvent.Done
        assertTrue(events.dropLast(1).all { it is HistoryEvent.Progress })
        assertEquals(done.download.header.total, done.download.records.size)

        val samples = historySamples(done.download)
        assertTrue(samples.size > 150, "samples ${samples.size}")
        assertEquals(samples.sortedBy { it.tMs }.map { it.tMs }, samples.map { it.tMs })
        val span = samples.last().tMs - samples.first().tMs
        assertTrue(span in 2 * 3_600_000L..3 * 3_600_000L, "span $span")
        assertTrue(samples.any { it.phase == Phase.HEATING })
        assertTrue(samples.any { it.phase == Phase.VENTILATING } || samples.any { it.phase == Phase.RUN_ON })
        assertTrue(samples.any { (it.powerW ?: 0) > 1000 })
        assertTrue(samples.all { it.tMs <= base + currentTime })
    }

    @Test
    fun fiveDemoTrips() = runTest {
        val f = fake(DemoScenario.DEFAULT)
        ready(f)
        val trips = (f.trips() as TripsResult.Ok).trips
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), trips.map { it.id })
        assertTrue(trips[3].open)
        assertNull(trips[3].endMs)
        assertFalse(trips[4].dated)
        assertTrue(trips[1].guess)
        assertTrue(trips[0].startHome && trips[0].endHome)
        assertEquals(24, trips[0].km)
        // km chain: each trip starts where the previous one ended
        for (i in 1 until trips.size) assertEquals(trips[i - 1].endKm, trips[i].startKm)
    }

    @Test
    fun consoleAndLogWorkInTheDemoToo() = runTest {
        val f = fake(DemoScenario.DEFAULT)
        ready(f)
        assertTrue(f.logStart())
        assertTrue(f.console("status").ok)
        assertTrue(f.logSnapshot().isNotEmpty())
        assertEquals(CommandFailure.REFUSED, f.console("format").failure)
        val o = f.setup(listOf(byteArrayOf(0x31, 1)))
        assertTrue(o.ok)
    }

    @Test
    fun stopEndsTheDemoLink() = runTest {
        val f = fake(DemoScenario.DEFAULT)
        ready(f)
        f.stop().join()
        assertIs<ConnState.Disconnected>(f.state.value)
        assertEquals(CommandFailure.NOT_CONNECTED, f.command(Cmd.query()).failure)
    }
}
