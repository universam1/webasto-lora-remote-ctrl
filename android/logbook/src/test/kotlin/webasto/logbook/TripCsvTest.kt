package webasto.logbook

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Expected strings are ported from the PWA test 'tripsCsv' in pwa/test/util.test.js and the rules of
// tripsCsv() in pwa/util.js (the PWA output was not run from Kotlin).
class TripCsvTest {
    private val bom = "﻿"
    private val head = "Abfahrt;Ankunft;km_Start;km_Ende;km;Start_Zuhause;Ziel_Zuhause"
    // Date.UTC(2026, 11, 12, 7, 30) and 08:05
    private val t0730 = 1_797_060_600_000L
    private val t0805 = t0730 + 35 * 60_000L

    @Test
    fun emptyListIsBomAndHeader() {
        assertEquals(bom + head, TripCsv.format(emptyList()))
    }

    @Test
    fun closedDatedTrip() {
        val csv = TripCsv.format(listOf(trip(1, t0730, t0805, startKm = 1000, endKm = 1024, startHome = true)))
        assertEquals(bom + head + "\r\n2026-12-12T07:30:00.000Z;2026-12-12T08:05:00.000Z;1000;1024;24;1;0", csv)
    }

    @Test
    fun openTripHasNoArrival() {
        val csv = TripCsv.format(listOf(trip(1, t0730, open = true, startKm = 1000)))
        assertEquals(bom + head + "\r\n2026-12-12T07:30:00.000Z;;1000;;;0;0", csv)
    }

    @Test
    fun unknownKm() {
        val csv = TripCsv.format(listOf(trip(1, t0730, t0805, endHome = true)))
        assertEquals(bom + head + "\r\n2026-12-12T07:30:00.000Z;2026-12-12T08:05:00.000Z;;;;0;1", csv)
    }

    @Test
    fun undatedTrip() {
        // Same row as the PWA test row 2: t({ startKm: 1024 })
        assertEquals(bom + head + "\r\n;;1024;;;0;0", TripCsv.format(listOf(trip(2, null, startKm = 1024))))
    }

    @Test
    fun noGermanDecimalCommaBecauseAllValuesAreIntegers() {
        val csv = TripCsv.format(listOf(trip(1, t0730, t0805, startKm = 123450, endKm = 123470)))
        assertTrue(csv.endsWith(";123450;123470;20;0;0"))
        assertTrue(',' !in csv)
    }

    @Test
    fun zoneAndLanguageDoNotChangeTheOutput() {
        val l = listOf(trip(1, t0730, t0805, startKm = 1, endKm = 2))
        val base = TripCsv.format(l)
        assertEquals(base, TripCsv.format(l, ZoneId.of("Pacific/Auckland"), false))
        assertEquals(base, TripCsv.format(l, ZoneId.of("Europe/Berlin"), true))
    }

    @Test
    fun rowsAreCrlfSeparatedWithoutTrailingBreak() {
        val csv = TripCsv.format(listOf(trip(1, t0730), trip(2, t0805)))
        assertEquals(3, csv.split("\r\n").size)
        assertTrue(!csv.endsWith("\n"))
    }

    @Test
    fun millisecondsAreAlwaysThreeDigits() {
        assertTrue(TripCsv.format(listOf(trip(1, t0730 + 7))).contains("T07:30:00.007Z"))
    }
}
