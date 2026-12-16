package dev.webasto.app

import java.io.File
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject
import webasto.protocol.parseStatus

// Mirrors the cases of pwa/test/util.test.js (stateSummary, vehicleText, shareText, roleLabel) and parser.test.js (resultText).
class StateSummaryTest {
    private val fmt = LiveFormat(Locale.GERMANY, ZoneOffset.UTC, false)
    private val now = LocalDateTime.of(2026, 11, 29, 20, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
    private fun sum(s: webasto.protocol.Status, at: Long? = null) = stateSummary(s, at, fmt)

    @Test
    fun plainOffHasNoClimateAndNoTarget() {
        val r = sum(statusOf(), now)
        assertEquals(listOf(HeroKind.OFF, "Aus", "", null, 18.4), listOf(r.kind, de(r.title), de(r.sub), r.target, r.interior))
    }

    @Test
    fun idleNamesTheStartThresholdAndTheEndTime() {
        val r = sum(statusOf(climateActive = true, climateStatus = 1, remainingMin = 90, interior = 21.4), now)
        assertEquals("Ziel erreicht", de(r.title))
        assertEquals("Startet unter 21 °C, Klima bis 21:30", de(r.sub))
        assertEquals(21, r.target)
    }

    @Test
    fun pauseNeverClaimsAStartThreshold() {
        val r = sum(statusOf(climateActive = true, climateStatus = 4, remainingMin = 90), now)
        assertEquals("Klima pausiert", de(r.title))
        assertEquals("Wartet nach dem letzten Heizlauf, Klima bis 21:30", de(r.sub))
    }

    @Test
    fun climateFaultsKeepTheirReason() {
        assertEquals("Fühlerfehler", de(sum(statusOf(climateActive = true, climateStatus = 5)).title))
        assertEquals("Boardbatterie zu niedrig", de(sum(statusOf(climateActive = true, climateStatus = 6)).title))
        val f = sum(statusOf(climateActive = true, climateStatus = 7))
        assertEquals(listOf("Start fehlgeschlagen", "Klima-Sitzung neu starten"), listOf(de(f.title), de(f.sub)))
        assertEquals("Klima wartet", de(sum(statusOf(climateActive = true, climateStatus = 0)).title))
    }

    @Test
    fun heatingInsideAClimateSession() {
        val r = sum(statusOf(phase = 2, climateActive = true, climateStatus = 3, remainingMin = 30), now)
        assertEquals(listOf(HeroKind.HEATING, "Heizt", "Klima bis 20:30"), listOf(r.kind, de(r.title), de(r.sub)))
    }

    @Test
    fun runOnAndVentilation() {
        assertEquals("Wasserpumpe läuft nach", de(sum(statusOf(phase = 3)).sub))
        assertEquals("Lüftet", de(sum(statusOf(phase = 4)).title))
        assertEquals(HeroKind.VENT, sum(statusOf(phase = 4)).kind)
        assertEquals(HeroKind.UNKNOWN, sum(statusOf(phase = 0)).kind)
        assertEquals("Unbekannt", de(sum(statusOf(phase = 0)).title))
    }

    @Test
    fun anErrorWinsOverThePhase() {
        val r = sum(statusOf(phase = 2, errorCode = 6))
        assertEquals(listOf(HeroKind.ERROR, "Überhitzung"), listOf(r.kind, de(r.title)))
        assertEquals("Fehler", de(sum(statusOf(phase = 5)).title))
        assertEquals("Fehler 7", de(errorInfo(7).title))
    }

    @Test
    fun noInteriorWithoutAValidSensorValue() {
        assertNull(sum(statusOf(interiorValid = false)).interior)
        assertNull(sum(statusOf(interior = null)).interior)
    }

    @Test
    fun stalenessFlagsStayVisible() {
        assertEquals(listOf("angenommen", "veraltet", "Bus schläft"), sum(statusOf(stale = true, busAwake = false, assumed = true)).flags.map(de))
        assertEquals(emptyList(), sum(statusOf(errorCode = 1, busAwake = false)).flags)
    }

    @Test
    fun theHeroSubJoinsTheStateAndTheFlags() {
        val r = sum(statusOf(phase = 3, stale = true, assumed = true))
        assertEquals("Wasserpumpe läuft nach. Daten angenommen, veraltet", de(heroSub(r)))
        assertEquals("", de(heroSub(sum(statusOf()))))
        assertEquals("Daten veraltet", de(heroSub(sum(statusOf(stale = true)))))
    }

    @Test
    fun theZuheizerRunIsNotRemoteHeating() {
        val aux = statusOf(phase = 2, aux = true, powerW = 1677)
        val r = sum(aux, now)
        assertEquals(HeroKind.HEATING, r.kind)
        assertEquals("Zuheizer läuft", de(r.title))
        assertTrue(de(r.sub).startsWith("Vom Fahrzeug gestartet"))
        assertEquals("Heizt", de(sum(statusOf(phase = 2), now).title))
        assertEquals("Nachlauf", de(sum(statusOf(phase = 3, aux = true), now).title))
        assertTrue(aux.auxRunning)
        assertTrue(de(shareText(aux, null, fmt)).startsWith("Standheizung: Zuheizer läuft"))
        assertTrue(de(shareText(statusOf(phase = 2), null, fmt)).startsWith("Standheizung: Heizt"))
    }

    @Test
    fun shareTextListsTheKnownValues() {
        val s = statusOf(
            phase = 2, errorCode = 0, outside = 2.8, coolant = 61.5, powerW = 4800, starterMv = 12300, boardMv = 13050,
            climateActive = true, targetC = 21, remainingMin = 75, interior = 18.6,
        )
        assertEquals(
            "Standheizung: Heizt · Innen 18,6 °C · Außen 2,8 °C · Kühlmittel 61,5 °C · Leistung 4,8 kW · Starterbatterie 12,3 V · " +
                "Boardbatterie 13,1 V · Klima 21 °C, Rest 1:15 h · Stand 20:00",
            de(shareText(s, now, fmt)),
        )
        assertEquals("Standheizung: Aus · Innen 18,4 °C", de(shareText(statusOf(), null, fmt)))
        assertEquals("Standheizung: Fehler", de(shareText(statusOf(phase = 5), null, fmt)).substringBefore(" · "))
        assertTrue(de(shareText(statusOf(errorCode = 6), null, fmt)).contains("Fehler: Überhitzung"))
    }

    @Test
    fun englishTextsAndDecimalPoint() {
        val en = LiveFormat(Locale.US, ZoneOffset.UTC, false)
        val s = statusOf(phase = 2, outside = 2.8, interior = 18.6, climateActive = true, remainingMin = 30)
        val text = Words.en(shareText(s, null, en))
        assertTrue(text.startsWith("Parking heater: Heating · Inside 18.6 °C · Outside 2.8 °C"), text)
        assertTrue(text.contains("Climate 21 °C, 0:30 h left"), text)
        assertEquals("Climate until 20:30", Words.en(stateSummary(s, now, en).sub))
    }

    @Test
    fun vehicleTextForUnknownAndFullValues() {
        val dash = LiveFormat.NONE
        val unk = vehicleText(statusOf(), fmt)
        assertEquals(List(10) { dash }, listOf(unk.engine, unk.speed, unk.fuel, unk.pedals, unk.gear, unk.reverse, unk.door, unk.lowBeam, unk.blower, unk.engineCoolant).map(de))
        val drive = vehicleText(
            statusOf(
                rpm = 1547, speedDkmh = 315, fuelLevelL = 33, engineRunning = true, clutch = false, brake = true, door = false,
                lowBeam = true, reverse = false, blower = true, gear = 0, engineCoolant = 59.2, ignition = true,
            ),
            fmt,
        )
        assertEquals(
            listOf("läuft, 1547 U/min", "32 km/h", "33 l", "Bremse getreten", "nicht erkannt", "nicht eingelegt", "zu", "an", "an", "59,2 °C"),
            listOf(drive.engine, drive.speed, drive.fuel, drive.pedals, drive.gear, drive.reverse, drive.door, drive.lowBeam, drive.blower, drive.engineCoolant).map(de),
        )
    }

    @Test
    fun vehicleTextDetails() {
        assertEquals("aus", de(vehicleText(statusOf(engineRunning = false, rpm = 0), fmt).engine))
        assertEquals("900 U/min", de(vehicleText(statusOf(rpm = 900), fmt).engine))
        assertEquals("Kupplung, Bremse getreten", de(vehicleText(statusOf(clutch = true, brake = true), fmt).pedals))
        assertEquals("nicht getreten", de(vehicleText(statusOf(clutch = false, brake = false), fmt).pedals))
        assertEquals("offen", de(vehicleText(statusOf(door = true), fmt).door))
        assertEquals("aus", de(vehicleText(statusOf(lowBeam = false), fmt).lowBeam))
        assertEquals("eingelegt", de(vehicleText(statusOf(reverse = true), fmt).reverse))
        assertEquals("aus", de(vehicleText(statusOf(blower = false), fmt).blower))
        // blower unknown with the key off while the bus data is there: say why
        assertEquals("nur mit Zündung", de(vehicleText(statusOf(door = false, ignition = false), fmt).blower))
        assertEquals(LiveFormat.NONE, de(vehicleText(statusOf(ignition = false), fmt).blower))
    }

    @Test
    fun gearText() {
        fun g(gear: Int?, speedDkmh: Int? = null, clutch: Boolean? = null, reverse: Boolean? = null) =
            de(vehicleText(statusOf(gear = gear, speedDkmh = speedDkmh, clutch = clutch, reverse = reverse), fmt).gear)
        assertEquals("1. Gang", g(1))
        assertEquals("3. Gang", g(3))
        assertEquals("höherer Gang (4./5.)", g(4))
        assertEquals("steht", g(0, 0))
        assertEquals("ausgekuppelt", g(0, 300, clutch = true))
        assertEquals("nicht erkannt", g(0, 300, clutch = false))
        assertEquals("Rückwärtsgang", g(0, 40, reverse = true))
        assertEquals(LiveFormat.NONE, g(null))
    }

    @Test
    fun roleAndDeviceTexts() {
        assertEquals("Fahrzeug", de(roleLabel(0)))
        assertEquals("Fernbedienung", de(roleLabel(1)))
        assertEquals("Gerät", de(roleLabel(9)))
        assertEquals("Fernbedienung, Status über Funk vom Fahrzeug", de(deviceLine(webasto.protocol.Info(1, 2, "x"))))
        assertEquals("Noch nicht verbunden", de(deviceLine(null)))
        assertEquals("Kein Gerät", de(deviceName(null, false)))
        assertEquals("Demo-Modus", de(deviceName(null, true)))
    }

    @Test
    fun resultAndStageTexts() {
        assertEquals("OK", de(resultText(1)))
        assertEquals("Nicht übernommen", de(resultText(3)))
        assertEquals("Ergebnis 42", de(resultText(42)))
        assertEquals("Fertig", de(stageText(3)))
        assertEquals("Stufe 9", de(stageText(9)))
        assertEquals("Heizt", de(phaseText(2)))
        assertEquals("Unbekannt", de(phaseText(7)))
    }

    @Test
    fun solarStateTexts() {
        assertEquals("Laden (Bulk)", de(solarStateText(3)))
        assertEquals("Externe Steuerung", de(solarStateText(252)))
        assertEquals("Laderegler-Zustand 8", de(solarStateText(8)))
    }

    @Test
    fun linkAgeLineOfTheSender() {
        assertEquals(
            "Funkkontakt zum Fahrzeug vor 12 s, Empfang gut (−71 dBm, Rauschabstand 8 dB)",
            de(linkAgeText(statusOf(rssi = -71, snr = 8, linkAgeS = 12))),
        )
        assertEquals(
            "Funkkontakt zum Fahrzeug vor mehr als 4 min, Empfang sehr schwach (−120 dBm, Rauschabstand −3 dB)",
            de(linkAgeText(statusOf(rssi = -120, snr = -3, linkAgeS = 255))),
        )
        assertTrue(de(linkAgeText(statusOf(rssi = -110))).contains("Empfang schwach"))
    }

    // Real wire data: every status vector of the PWA tests goes through all text functions.
    @Test
    fun everyStatusVectorGivesTexts() {
        val file = listOf(File("../../pwa/test/vectors.json"), File("pwa/test/vectors.json")).first { it.isFile }
        val arr = JSONObject(file.readText()).getJSONArray("bleStatusV1")
        assertTrue(arr.length() >= 4)
        for (i in 0 until arr.length()) {
            val hex = arr.getJSONObject(i).getString("hex")
            val s = parseStatus(ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() })!!
            val sum = sum(s, now)
            for (p in listOf(sum.title, sum.sub, heroSub(sum), shareText(s, now, fmt), linkAgeText(s), errorInfo(s.errorCode).help)) {
                de(p); Words.en(p)
            }
            val v = vehicleText(s, fmt)
            for (p in listOf(v.engine, v.engineCoolant, v.speed, v.gear, v.reverse, v.pedals, v.door, v.lowBeam, v.blower, v.fuel)) {
                de(p); Words.en(p)
            }
            s.solar?.state?.let { de(solarStateText(it)) }
        }
    }
}
