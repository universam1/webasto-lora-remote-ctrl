package dev.webasto.app

import androidx.lifecycle.Lifecycle
import java.util.concurrent.Executor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppViewModelTest {
    private class Queue : Executor {
        val jobs = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { jobs.addLast(command) }
        fun runAll() { while (jobs.isNotEmpty()) jobs.removeFirst().run() }
    }

    private val inline = Executor { it.run() }

    @Test
    fun resultReachesTheStateAfterTheActivityIsGone() {
        val work = Queue()
        val ui = Queue()
        val vm = AppViewModel(work, ui)
        var reported: Result<Int>? = null
        vm.runBusy({ 42 }) { reported = it }
        assertTrue(vm.ui.busy)
        // A rotation here changes nothing: the next activity reads the same view model.
        work.runAll()
        assertTrue(vm.ui.busy)
        ui.runAll()
        assertFalse(vm.ui.busy)
        assertEquals(42, reported?.getOrNull())
    }

    @Test
    fun failureOfTheJobIsReportedAndClearsBusy() {
        val vm = AppViewModel(inline, inline)
        var reported: Result<Int>? = null
        vm.runBusy<Int>({ error("boom") }) { reported = it }
        assertFalse(vm.ui.busy)
        assertEquals("boom", reported?.exceptionOrNull()?.message)
    }

    @Test
    fun typedValuesSurviveBecauseTheViewModelHoldsThem() {
        val vm = AppViewModel(inline, inline)
        vm.passphrase = "geheim"
        vm.sendOld = true
        vm.form = ForwardingForm(ncUrl = "https://nc.example", mqttPassword = "pw")
        val d = vm.draft()
        assertEquals("geheim", d.passphrase)
        assertTrue(d.sendOld)
        d.onForm(d.form.copy(ncUser = "u"))
        assertEquals("u", vm.form.ncUser)
        assertEquals("pw", vm.form.mqttPassword)
    }

    @Test
    fun savedConfigFillsTheFormOnlyOnce() {
        val vm = AppViewModel(inline, inline)
        vm.loadForm { ForwardingForm(ncUser = "first") }
        vm.form = vm.form.copy(ncUser = "typed")
        vm.loadForm { ForwardingForm(ncUser = "second") }
        assertEquals("typed", vm.form.ncUser)
    }

    @Test
    fun savedFormIsNormalisedUnlessTheUserKeptTyping() {
        val vm = AppViewModel(inline, inline)
        val submitted = ForwardingForm(mqttHost = " broker ", mqttPort = "1883")
        val cfg = assertNotNull(submitted.toConfig())
        vm.form = submitted
        vm.saved(submitted, cfg)
        assertEquals("broker", vm.form.mqttHost)
        val typing = vm.form.copy(mqttUser = "x")
        vm.form = typing
        vm.saved(submitted, cfg)
        assertEquals(typing, vm.form)
    }

    @Test
    fun keyChangedCountsUp() {
        val vm = AppViewModel(inline, inline)
        val before = vm.keyRev
        vm.keyChanged()
        assertEquals(before + 1, vm.keyRev)
    }

    @Test
    fun linkIsTakenOnlyWhileStarted() {
        assertFalse(shouldAttach(Lifecycle.State.INITIALIZED))
        assertFalse(shouldAttach(Lifecycle.State.CREATED))
        assertFalse(shouldAttach(Lifecycle.State.DESTROYED))
        assertTrue(shouldAttach(Lifecycle.State.STARTED))
        assertTrue(shouldAttach(Lifecycle.State.RESUMED))
    }

    @Test
    fun demoExtrasApplyOnlyToDebugBuilds() {
        assertNull(demoRequest(false, true, true, "heat"))
        assertNull(demoRequest(true, false, true, "heat"))
        val on = assertNotNull(demoRequest(true, true, true, "heat"))
        assertTrue(on.enabled)
        assertEquals(DemoScenario.HEAT, on.scenario)
        val off = assertNotNull(demoRequest(true, true, false, null))
        assertFalse(off.enabled)
        assertEquals(DemoScenario.DEFAULT, off.scenario)
    }
}
