package dev.webasto.app

import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import webasto.protocol.Proto

class ClimateLogicTest {
    private val fmt = LiveFormat(Locale.GERMANY, ZoneOffset.UTC, false)
    private fun bytes(c: Cmd, id: Int) = c.encode(id).map { it.toInt() and 0xFF }

    @Test
    fun theTargetStaysInsideWhatTheFirmwareAccepts() {
        assertEquals(10, ClimateLogic.clampTarget(3))
        assertEquals(10, ClimateLogic.clampTarget(10))
        assertEquals(24, ClimateLogic.clampTarget(24))
        assertEquals(24, ClimateLogic.clampTarget(99))
        assertEquals(20, ClimateLogic.targetOrDefault(0))
        assertEquals(16, ClimateLogic.targetOrDefault(16))
        assertEquals(24, ClimateLogic.targetOrDefault(30))
    }

    @Test
    fun theDurationIsAMultipleOfTenBetween10And480() {
        assertEquals(10, ClimateLogic.snapDuration(0))
        assertEquals(10, ClimateLogic.snapDuration(-40))
        assertEquals(10, ClimateLogic.snapDuration(5))
        assertEquals(10, ClimateLogic.snapDuration(14))
        assertEquals(20, ClimateLogic.snapDuration(15))
        assertEquals(120, ClimateLogic.snapDuration(120))
        assertEquals(480, ClimateLogic.snapDuration(475))
        assertEquals(480, ClimateLogic.snapDuration(485))
        assertEquals(480, ClimateLogic.snapDuration(9999))
        assertEquals(120, ClimateLogic.durationOrDefault(0))
        assertEquals(90, ClimateLogic.durationOrDefault(88))
    }

    @Test
    fun presetsMatchOnlyTheirExactPair() {
        assertEquals("comfort", ClimateLogic.matchPreset(21, 240))
        assertEquals("eco", ClimateLogic.matchPreset(16, 480))
        assertEquals("frost", ClimateLogic.matchPreset(10, 480))
        assertNull(ClimateLogic.matchPreset(21, 120))
        assertNull(ClimateLogic.matchPreset(20, 240))
        assertEquals(listOf("Komfort 21 °C / 4 h", "Eco 16 °C / 8 h", "Frostschutz 10 °C / 8 h"), ClimateLogic.PRESETS.map { de(ClimateLogic.presetLabel(it)) })
        assertEquals("Comfort 21 °C / 4 h", Words.en(ClimateLogic.presetLabel(ClimateLogic.PRESETS[0])))
    }

    @Test
    fun durationLabels() {
        assertEquals("2 h", de(ClimateLogic.durationLabel(120, fmt)))
        assertEquals("1 h 30 min", de(ClimateLogic.durationLabel(90, fmt)))
        assertEquals("45 min", de(ClimateLogic.durationLabel(45, fmt)))
        assertEquals("8 h", de(ClimateLogic.durationLabel(480, fmt)))
        assertEquals("2 h 0 min", de(fmt.duration(120)))
        assertEquals("1 h 30 min", de(fmt.duration(90)))
        assertEquals("45 min", de(fmt.duration(45)))
    }

    @Test
    fun theDialAngleRunsFrom150To390() {
        assertEquals(150.0, ClimateLogic.dialAngle(10), 1e-9)
        assertEquals(390.0, ClimateLogic.dialAngle(24), 1e-9)
        assertEquals(270.0, ClimateLogic.dialAngle(17), 1e-9)
        assertEquals(150.0, ClimateLogic.dialAngle(3), 1e-9)
    }

    @Test
    fun aTouchOnTheKnobGivesTheValueBack() {
        for (v in 10..24) {
            val (x, y) = ClimateLogic.polar(ClimateLogic.dialAngle(v), 80.0)
            assertEquals(v, ClimateLogic.dialValue(x - 100, y - 100), "value $v")
        }
    }

    @Test
    fun theGapAtTheBottomSnapsToTheNearerEnd() {
        assertEquals(24, ClimateLogic.dialValue(40.0, 80.0))
        assertEquals(10, ClimateLogic.dialValue(-40.0, 80.0))
        for (a in 0 until 360 step 7) {
            val v = ClimateLogic.dialValue(cos(Math.toRadians(a.toDouble())), sin(Math.toRadians(a.toDouble())))
            assertTrue(v in 10..24, "angle $a gave $v")
        }
    }

    @Test
    fun theStartCommandCarriesOnlyValidValues() {
        assertEquals(listOf(Proto.OP_CLIMATE_SET, 7, 24, 224, 1), bytes(climateStartCmd(99, 9999), 7))
        assertEquals(listOf(Proto.OP_CLIMATE_SET, 1, 21, 240, 0), bytes(climateStartCmd(21, 240), 1))
        assertEquals(listOf(Proto.OP_CLIMATE_SET, 2, 10, 10, 0), bytes(climateStartCmd(2, 3), 2))
    }

    @Test
    fun theRingShowsTheRemainingShareOfTheSession() {
        val s = statusOf(phase = 2, climateActive = true, climateStatus = 3, targetC = 21, durationMin = 240, remainingMin = 60)
        val now = 1_700_000_000_000L
        val v = climateView(s, stateSummary(s, now, fmt), now, fmt)
        assertEquals(0.25f, v.fraction)
        assertEquals("1:00 h", de(v.ringValue))
        assertEquals("noch", de(v.ringLabel))
        assertEquals("Klima-Sitzung noch 1 h 0 min", de(v.ringDescription))
        assertTrue(de(v.subText).startsWith("Ziel 21 °C, bis "), de(v.subText))
    }

    @Test
    fun withoutASessionTheRingIsEmpty() {
        val s = statusOf()
        val v = climateView(s, stateSummary(s, null, fmt), 0, fmt)
        assertEquals(0f, v.fraction)
        assertEquals(LiveFormat.NONE, de(v.ringValue))
        assertEquals("aus", de(v.ringLabel))
        assertEquals("Keine Klima-Sitzung", de(v.stateText))
        assertEquals("Wähle Ziel und Dauer und starte eine Sitzung.", de(v.subText))
        val over = statusOf(climateActive = true, durationMin = 60, remainingMin = 90)
        assertEquals(1f, climateView(over, stateSummary(over, null, fmt), 0, fmt).fraction)
    }
}
