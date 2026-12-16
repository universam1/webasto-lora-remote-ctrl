package dev.webasto.app

import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import webasto.protocol.GAP_MS
import webasto.protocol.Role
import webasto.protocol.historySampleOf

class ConnViewTest {
    @Test
    fun withoutASessionTheChipIsOffAndTheHintSaysWhy() {
        val none = connView(null, false)
        assertEquals(ChipKind.OFF, none.kind)
        assertTrue(none.showConnect)
        assertFalse(none.showDisconnect)
        assertNull(none.message)
        assertTrue(de(connView(null, false, NoSession.NO_KEY).message!!).startsWith("Passphrase fehlt"))
        assertTrue(de(connView(null, false, NoSession.NO_DEVICE).message!!).startsWith("Noch kein Gerät zugeordnet"))
        assertTrue(de(connView(null, false, NoSession.NO_PERMISSION).message!!).startsWith("Die Bluetooth-Berechtigung fehlt"))
    }

    @Test
    fun theStatesOfTheLink() {
        val off = connView(ConnState.Disconnected(), false)
        assertEquals(ChipKind.OFF, off.kind)
        assertEquals("Getrennt", de(off.text))
        assertTrue(off.showConnect)

        val retry = connView(ConnState.Disconnected(5), false)
        assertEquals(ChipKind.BUSY, retry.kind)
        assertEquals("Getrennt, neuer Versuch in 5 s", de(retry.text))
        assertTrue(retry.showDisconnect)

        for (st in listOf(ConnState.Connecting, ConnState.Authenticating)) {
            val v = connView(st, false)
            assertEquals(ChipKind.BUSY, v.kind)
            assertEquals("Verbinde …", de(v.text))
            assertTrue(v.showDisconnect)
            assertFalse(v.showConnect)
        }

        val ready = connView(ConnState.Ready, false)
        assertEquals(ChipKind.OK, ready.kind)
        assertEquals("Verbunden", de(ready.text))
        assertTrue(ready.connected && ready.showDisconnect && !ready.showConnect)
        assertEquals("Verbunden (Demo)", de(connView(ConnState.Ready, true).text))
        assertEquals("Connected (demo)", Words.en(connView(ConnState.Ready, true).text))
    }

    @Test
    fun failuresKeepTheirAdvice() {
        val pass = connView(ConnState.Failed(FailReason.WRONG_PASSPHRASE, ""), false)
        assertEquals(ChipKind.ERR, pass.kind)
        assertEquals("Passphrase falsch", de(pass.text))
        assertTrue(pass.openGuide && pass.showConnect)
        assertNotNull(pass.message)

        val fw = connView(ConnState.Failed(FailReason.INCOMPATIBLE_FIRMWARE, ""), false)
        assertEquals(ChipKind.ERR, fw.kind)
        assertFalse(fw.openGuide)
        assertTrue(de(fw.message!!).contains("Firmware"))

        for (r in listOf(FailReason.TIMEOUT, FailReason.OTHER)) {
            val v = connView(ConnState.Failed(r, "kein Gerät gefunden"), false)
            assertEquals(ChipKind.OFF, v.kind)
            assertTrue(v.showRetry && !v.showConnect && v.openGuide)
            assertEquals("kein Gerät gefunden", de(v.message!!))
        }
    }

    @Test
    fun deviceLines() {
        assertEquals("Fahrzeug", de(roleLabel(Role.RECEIVER)))
        assertEquals("Fernbedienung", de(roleLabel(Role.SENDER)))
        assertEquals("Demo-Modus", de(deviceName(null, true)))
        assertEquals("Kein Gerät", de(deviceName(null, false)))
        assertEquals("Noch nicht verbunden", de(deviceLine(null)))
    }
}

class LiveFormatTest {
    private val de = LiveFormat(Locale.GERMANY, ZoneOffset.UTC, false)
    private val en = LiveFormat(Locale.US, ZoneOffset.UTC, true)
    private val day = 1_699_920_000_000L

    @Test
    fun numbers() {
        assertEquals("18,4", de.num(18.44))
        assertEquals("18.4", en.num(18.44))
        assertEquals("-", de.num(null))
        assertEquals("-", de.num(Double.NaN))
        assertEquals("1.234", de.int(1234))
        assertEquals("1,234", en.int(1234))
        assertEquals("+1,5", de.signed(1.5))
        assertEquals("−0,3", de.signed(-0.3))
        assertEquals(',', de.decimal)
        assertEquals('.', en.decimal)
    }

    @Test
    fun clock() {
        assertEquals("13:05", de.clock(day + 47_100_000))
        assertEquals("1:05 PM", en.clock(day + 47_100_000))
        assertEquals("12:30 AM", en.clock(day + 1_800_000))
        assertEquals("12:00 PM", en.clock(day + 43_200_000))
    }

    @Test
    fun agesAndDurations() {
        assertEquals("Noch keine Daten", de(de.ago(null)))
        assertEquals("vor 45 s", de(de.ago(45_000)))
        assertEquals("vor 1 min", de(de.ago(90_000)))
        assertEquals("vor 2 h", de(de.ago(2 * 3_600_000L)))
        assertEquals("vor 0 s", de(de.ago(-5000)))
        assertEquals("1:30", de.hm(90))
        assertEquals("0:00", de.hm(-5))
        assertEquals("2 h 0 min", de(de.duration(120)))
        assertEquals("45 min", de(de.duration(45)))
        assertEquals("2 h 0 min", Words.en(en.duration(120)))
    }
}

class StatusRecorderTest {
    private val t0 = 1_700_000_000_000L

    @Test
    fun oneSampleEveryFiveSecondsAndTheFirstOpensALine() {
        val rec = StatusRecorder()
        val s = statusOf(phase = 2)
        val first = rec.offer(s, t0)
        assertNotNull(first)
        assertTrue(first.gap)
        assertNull(rec.offer(s, t0 + 2000))
        assertNull(rec.offer(s, t0 + 4999))
        val next = rec.offer(s, t0 + 5000)
        assertNotNull(next)
        assertFalse(next.gap)
    }

    @Test
    fun aChangeOfPhaseClimateStatusOrErrorSamplesAtOnce() {
        val rec = StatusRecorder()
        rec.offer(statusOf(phase = 1), t0)
        assertNotNull(rec.offer(statusOf(phase = 2), t0 + 1000))
        assertNotNull(rec.offer(statusOf(phase = 2, climateStatus = 3), t0 + 2000))
        assertNotNull(rec.offer(statusOf(phase = 2, climateStatus = 3, errorCode = 6), t0 + 3000))
        assertNull(rec.offer(statusOf(phase = 2, climateStatus = 3, errorCode = 6), t0 + 3500))
    }

    @Test
    fun aGapStartsANewLine() {
        val rec = StatusRecorder()
        val s = statusOf()
        rec.offer(s, t0)
        rec.markGap()
        assertTrue(rec.offer(s, t0 + 5000)!!.gap)
        assertFalse(rec.offer(s, t0 + 10_000)!!.gap)
        assertTrue(rec.offer(s, t0 + 10_000 + GAP_MS + 1)!!.gap)
    }

    @Test
    fun timeThatDoesNotAdvanceIsIgnored() {
        val rec = StatusRecorder()
        val s = statusOf()
        rec.offer(s, t0)
        assertNull(rec.offer(s, t0))
        assertNull(rec.offer(statusOf(phase = 2), t0 - 1000))
    }
}

class TrendBufferTest {
    private val t0 = 1_700_000_000_000L
    private fun sample(t: Long) = historySampleOf(statusOf(), t)

    @Test
    fun itKeepsTheWindowAndAMargin() {
        val b = TrendBuffer()
        for (m in 0..60 step 5) b.add(sample(t0 + m * 60_000L))
        val first = b.samples.value.first().tMs
        val last = b.samples.value.last().tMs
        assertEquals(t0 + 60 * 60_000L, last)
        assertTrue(first >= last - TrendBuffer.WINDOW_MS - TrendBuffer.MARGIN_MS)
        assertTrue(first <= last - TrendBuffer.WINDOW_MS)
    }

    @Test
    fun seedAddsOnlyOlderSamples() {
        val b = TrendBuffer()
        b.add(sample(t0 + 10_000))
        b.add(sample(t0 + 20_000))
        b.seed(listOf(sample(t0 + 15_000), sample(t0 - 5000), sample(t0 - 10_000)))
        assertEquals(listOf(t0 - 10_000, t0 - 5000, t0 + 10_000, t0 + 20_000), b.samples.value.map { it.tMs })
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LiveTrendTest {
    private val base = 1_700_000_000_000L
    private fun TestScope.fake(s: DemoScenario) = FakeSession(backgroundScope, s, { base + currentTime })

    @Test
    fun theLiveStatusFillsTheBufferEveryFiveSeconds() = runTest {
        val f = fake(DemoScenario.HEAT)
        val buf = TrendBuffer()
        LiveTrend.collect(backgroundScope, f, buf)
        runCurrent()
        f.start()
        f.awaitReady()
        advanceTimeBy(30_000)
        val s = buf.samples.value
        assertTrue(s.size in 5..8, "samples ${s.size}")
        assertTrue(s.first().gap)
        assertTrue(s.drop(1).none { it.gap })
        assertTrue(s.zipWithNext().all { (a, b) -> b.tMs > a.tMs })
        assertNotNull(s.last().interior)
    }

    @Test
    fun aDroppedLinkStartsANewLine() = runTest {
        val f = fake(DemoScenario.DEFAULT)
        val buf = TrendBuffer()
        LiveTrend.collect(backgroundScope, f, buf)
        f.start()
        f.awaitReady()
        advanceTimeBy(12_000)
        val before = buf.samples.value.size
        f.stop().join()
        runCurrent()
        f.start()
        f.awaitReady()
        advanceTimeBy(8_000)
        val after = buf.samples.value
        assertTrue(after.size > before)
        assertTrue(after.drop(before).first().gap)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CommandRunnerTest {
    private val base = 1_700_000_000_000L
    private fun TestScope.fake() = FakeSession(backgroundScope, DemoScenario.DEFAULT, { base + currentTime })
    private val heat = phrase(R.string.btn_heat)

    @Test
    fun theLineFollowsTheStagesAndEndsWithTheResult() = runTest {
        val f = fake()
        f.start()
        f.awaitReady()
        val runner = CommandRunner(backgroundScope)
        assertEquals(LineKind.IDLE, runner.line.value.kind)
        assertEquals("Noch kein Befehl gesendet", de(runner.line.value.text))

        val job = runner.run(f, heat, Cmd.heat())
        runCurrent()
        assertEquals(LineKind.RUNNING, runner.line.value.kind)
        assertEquals("Eingereiht", de(runner.line.value.text))
        advanceTimeBy(500)
        assertEquals("Gesendet", de(runner.line.value.text))
        job.join()
        assertEquals(LineKind.OK, runner.line.value.kind)
        assertEquals("Heizen: Fertig: OK", de(runner.line.value.text))
        assertEquals("Heat: Done: OK", Words.en(phrase(R.string.cmd_result, phrase(R.string.btn_heat), stagePhrase(webasto.protocol.CommandResult(1, 3, 1, 0)))))
    }

    @Test
    fun aCommandWithoutALinkEndsInTheErrorLine() = runTest {
        val f = fake()
        val runner = CommandRunner(backgroundScope)
        runner.run(f, heat, Cmd.heat()).join()
        assertEquals(LineKind.ERR, runner.line.value.kind)
        assertEquals("Heizen: Nicht verbunden", de(runner.line.value.text))
    }

    @Test
    fun failureTexts() {
        assertEquals("Befehl läuft noch", de(outcomePhrase(CommandOutcome.failed(CommandFailure.BUSY))))
        assertEquals("Zeitüberschreitung", de(outcomePhrase(CommandOutcome.failed(CommandFailure.TIMEOUT))))
        assertEquals("Verbindung getrennt", de(outcomePhrase(CommandOutcome.failed(CommandFailure.DISCONNECTED))))
        assertEquals("Senden fehlgeschlagen: GATT 133", de(outcomePhrase(CommandOutcome.failed(CommandFailure.SEND_FAILED, "GATT 133"))))
        assertEquals("Senden fehlgeschlagen", de(outcomePhrase(CommandOutcome.failed(CommandFailure.SEND_FAILED))))
        assertEquals("Befehl abgelehnt", de(outcomePhrase(CommandOutcome.failed(CommandFailure.REFUSED))))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DemoScenarioSummaryTest {
    private val base = 1_700_000_000_000L
    private val fmt = LiveFormat(Locale.GERMANY, ZoneOffset.UTC, false)

    private suspend fun TestScope.summaryOf(sc: DemoScenario): Pair<webasto.protocol.Status, Summary> {
        val f = FakeSession(backgroundScope, sc, { base + currentTime })
        f.start()
        f.awaitReady()
        val s = f.status.first { it != null }!!.status
        return s to stateSummary(s, base, fmt)
    }

    @Test
    fun heat() = runTest {
        val (s, sum) = summaryOf(DemoScenario.HEAT)
        assertEquals(HeroKind.HEATING, sum.kind)
        assertEquals("Heizt", de(sum.title))
        assertNotNull(sum.interior)
        assertTrue(shareText(s, base, fmt).let(de).startsWith("Standheizung: Heizt"))
    }

    @Test
    fun vent() = runTest {
        val (_, sum) = summaryOf(DemoScenario.VENT)
        assertEquals(HeroKind.VENT, sum.kind)
        assertEquals("Lüftet", de(sum.title))
    }

    @Test
    fun err() = runTest {
        val (_, sum) = summaryOf(DemoScenario.ERR)
        assertEquals(HeroKind.ERROR, sum.kind)
        assertEquals("Überhitzung", de(sum.title))
        assertEquals("Überhitzung", de(errorInfo(6).title))
    }

    @Test
    fun nosensor() = runTest {
        val (_, sum) = summaryOf(DemoScenario.NOSENSOR)
        assertNull(sum.interior)
    }

    @Test
    fun stale() = runTest {
        val (_, sum) = summaryOf(DemoScenario.STALE)
        val flags = sum.flags.map(de)
        assertTrue("veraltet" in flags, "$flags")
        assertTrue("Bus schläft" in flags, "$flags")
    }

    @Test
    fun sender() = runTest {
        val f = FakeSession(backgroundScope, DemoScenario.SENDER, { base + currentTime })
        f.start()
        f.awaitReady()
        assertEquals(Role.SENDER, f.role)
        assertEquals("Fernbedienung", de(roleLabel(f.role)))
        assertFalse(f.status.value!!.status.hasSolar)
        assertEquals("Fernbedienung, Status über Funk vom Fahrzeug", de(deviceLine(f.info.value)))
        assertEquals("Sender", de(deviceName(f.info.value, false)))
    }

    @Test
    fun aux() = runTest {
        val (_, sum) = summaryOf(DemoScenario.AUX)
        assertEquals(HeroKind.HEATING, sum.kind)
        assertEquals("Zuheizer läuft", de(sum.title))
    }
}
