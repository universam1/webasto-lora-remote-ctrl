package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import webasto.protocol.Role

@OptIn(ExperimentalCoroutinesApi::class)
class LinkOwnerTest {
    private val k = ByteArray(32) { (it + 1).toByte() }
    private val receiver = "AA:BB:CC:DD:EE:01"
    private val sender = "AA:BB:CC:DD:EE:02"

    private class Rig(val scope: TestScope, key: ByteArray, var demo: DemoScenario? = null, var hasKey: Boolean = true) {
        val units = mutableMapOf<String, FakeReceiver>()
        var made = 0
        val owner = LinkOwner(
            scope.backgroundScope,
            real = { address ->
                if (!hasKey) null else {
                    made++
                    val rx = units.getOrPut(address) { FakeReceiver(key, role = if (address.endsWith("02")) Role.SENDER else Role.RECEIVER) }
                    GattSession(address, rx, key, scope.backgroundScope, clock = { scope.testScheduler.currentTime })
                }
            },
            demo = { demo },
            fake = { FakeSession(scope.backgroundScope, it, { scope.testScheduler.currentTime + 1_700_000_000_000L }) },
            graceMs = 2000,
            loader = StandardTestDispatcher(scope.testScheduler),
        )

        // The real session loads on the loader; the test lets it run.
        fun connect(address: String?): DeviceSession? = owner.connect(address) ?: run {
            scope.testScheduler.runCurrent()
            owner.current(address)
        }
    }

    @Test
    fun theVisitRunsOnTheSessionOfTheOpenScreen() = runTest {
        val rig = Rig(this, k)
        val screen = rig.connect(receiver)!!
        screen.awaitReady()
        val rx = rig.units.getValue(receiver)

        val visit = rig.owner.acquireVisit(receiver)!!
        assertSame(screen, visit)
        assertEquals(1, rig.made)
        // the visit's steps use the connection that is already up
        assertTrue(visit.setTime(1_700_000_000).ok)
        assertEquals(3, (visit.trips() as TripsResult.Ok).trips.size)
        assertEquals(1, rx.connects)

        rig.owner.releaseVisit(receiver).join()
        assertIs<ConnState.Ready>(screen.state.value)
        assertEquals(0, rx.disconnects)
        assertEquals(1, rig.owner.holds(receiver))
    }

    @Test
    fun theScreenAttachingDuringAVisitJoinsTheRunningSession() = runTest {
        val rig = Rig(this, k)
        val visit = rig.owner.acquireVisit(receiver)!!
        visit.awaitReady()
        val screen = rig.connect(receiver)!!
        assertSame(visit, screen)
        assertEquals(1, rig.made)
        assertEquals(2, rig.owner.holds(receiver))

        // The visit ends first: the link stays for the screen.
        rig.owner.releaseVisit(receiver).join()
        assertIs<ConnState.Ready>(screen.state.value)
        assertEquals(0, rig.units.getValue(receiver).disconnects)

        // The screen leaves: closed after the grace time.
        rig.owner.release(receiver)
        advanceTimeBy(1999)
        assertIs<ConnState.Ready>(screen.state.value)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(ConnState.Disconnected(), screen.state.value)
        assertEquals(1, rig.units.getValue(receiver).disconnects)
        assertEquals(0, rig.owner.holds(receiver))
    }

    @Test
    fun aVisitAloneClosesTheLinkWhenItEnds() = runTest {
        val rig = Rig(this, k)
        val s = rig.owner.acquireVisit(receiver)!!
        s.awaitReady()
        rig.owner.releaseVisit(receiver).join()
        assertEquals(ConnState.Disconnected(), s.state.value)
        assertEquals(1, rig.units.getValue(receiver).disconnects)
        // the next visit gets a new session
        val s2 = rig.owner.acquireVisit(receiver)!!
        assertNotSame(s, s2)
        assertEquals(2, rig.made)
    }

    @Test
    fun aVisitDoesNotRetryButTheScreenDoes() = runTest {
        val rig = Rig(this, k)
        val rx = FakeReceiver(k).also { it.connectFailures = 2 }
        rig.units[receiver] = rx
        val visit = rig.owner.acquireVisit(receiver)!!
        assertIs<ConnState.Failed>(visit.state.first { it is ConnState.Failed })
        assertEquals(1, rx.connects)

        // A screen that joins before the first failure turns retry on.
        val rx2 = FakeReceiver(k).also { it.connectFailures = 2 }
        rig.units[sender.replace("02", "03")] = rx2
        val a = sender.replace("02", "03")
        rig.owner.acquireVisit(a)
        val s = rig.connect(a)!!
        s.awaitReady()
        assertEquals(3, rx2.connects)
    }

    @Test
    fun theScreenLeavingAndComingBackInsideTheGraceTimeKeepsTheLink() = runTest {
        val rig = Rig(this, k)
        val s = rig.connect(receiver)!!
        s.awaitReady()
        rig.owner.release(receiver)
        advanceTimeBy(1500)
        assertSame(s, rig.connect(receiver))
        advanceTimeBy(10_000)
        runCurrent()
        assertIs<ConnState.Ready>(s.state.value)
        assertEquals(1, rig.units.getValue(receiver).connects)
    }

    @Test
    fun aSecondUnitGetsItsOwnConnection() = runTest {
        val rig = Rig(this, k)
        val rxSession = rig.connect(receiver)!!
        val txSession = rig.connect(sender)!!
        rxSession.awaitReady()
        txSession.awaitReady()
        assertNotSame(rxSession, txSession)
        assertEquals(Role.RECEIVER, rxSession.role)
        assertEquals(Role.SENDER, txSession.role)
        assertEquals(1, rig.units.getValue(receiver).connects)
        assertEquals(1, rig.units.getValue(sender).connects)
        // addresses are matched case-insensitively
        assertSame(txSession, rig.connect(sender.lowercase()))
        assertEquals(2, rig.made)

        // releaseAll lets go of both
        rig.owner.releaseAll()
        advanceTimeBy(2500)
        runCurrent()
        assertEquals(ConnState.Disconnected(), rxSession.state.value)
        assertEquals(ConnState.Disconnected(), txSession.state.value)
    }

    @Test
    fun withoutAKeyThereIsNoSession() = runTest {
        val rig = Rig(this, k, hasKey = false)
        assertNull(rig.connect(receiver))
        assertNull(rig.owner.acquireVisit(receiver))
        assertNull(rig.connect(null))
    }

    @Test
    fun demoModeGivesTheScreenAFakeAndLeavesTheVisitOnTheRealUnit() = runTest {
        val rig = Rig(this, k, demo = DemoScenario.HEAT)
        val screen = rig.connect(null)!!
        assertIs<FakeSession>(screen)
        assertEquals(DemoScenario.HEAT, screen.scenario)
        screen.awaitReady()

        val visit = rig.owner.acquireVisit(receiver)!!
        assertIs<GattSession>(visit)
        visit.awaitReady()
        assertEquals(1, rig.units.getValue(receiver).connects)

        // a changed scenario replaces the demo session
        rig.demo = DemoScenario.SENDER
        val other = rig.connect(null)!!
        assertNotSame(screen, other)
        runCurrent()
        assertEquals(ConnState.Disconnected(), screen.state.value)

        // demo off: the real unit
        rig.demo = null
        rig.owner.release(null)
        val real = rig.connect(receiver)!!
        assertSame(visit, real)
        rig.owner.releaseVisit(receiver)
    }

    @Test
    fun aScreenFollowsTheSessionAcrossAClosedAndReopenedLink() = runTest {
        val rig = Rig(this, k)
        val seen = mutableListOf<DeviceSession?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.owner.session(receiver).toList(seen) }
        assertEquals(listOf<DeviceSession?>(null), seen)

        val first = rig.connect(receiver)!!
        first.awaitReady()
        rig.owner.release(receiver)
        advanceTimeBy(2500)
        runCurrent()
        val second = rig.connect(receiver)!!
        assertNotSame(first, second)
        assertEquals(listOf(null, first, null, second), seen)
        assertSame(second, rig.owner.session(receiver).first())

        // the screen shows the demo session while demo mode is on
        rig.demo = DemoScenario.AUX
        val demo = rig.connect(null)!!
        assertSame(demo, rig.owner.session(null).first())
    }

    @Test
    fun resetClosesEverythingForAChangedKey() = runTest {
        val rig = Rig(this, k)
        val s = rig.connect(receiver)!!
        s.awaitReady()
        rig.owner.resetAll()
        runCurrent()
        assertEquals(ConnState.Disconnected(), s.state.value)
        val s2 = rig.connect(receiver)!!
        assertNotSame(s, s2)
    }
}
