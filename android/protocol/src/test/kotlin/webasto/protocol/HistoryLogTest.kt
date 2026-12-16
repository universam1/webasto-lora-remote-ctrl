package webasto.protocol

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Mirrors the log cases of pwa/test/history.test.js and pwa/test/receiver_history.test.js (fill, compact, load, recorder, CSV).
class HistoryLogTest {
    private val min = 60000L
    private val t0 = 1767268800000L // 2026-01-01 12:00:00 UTC

    private fun mk(
        t: Long, phase: Int? = 1, powerW: Int? = 0, fuel: Int? = 0, coolant: Double? = 20.0, interior: Double? = 18.0, outside: Double? = 5.0,
        starterMv: Int? = 12600, climate: Int? = 0, target: Int? = null, gap: Boolean = false, weight: Int = 1,
        boardMv: Int? = null, pvW: Int? = null, yieldWh: Int? = null, period: Long = 0, remote: Boolean = false,
    ) = HistorySample(
        tMs = t, phase = phase, powerW = powerW, fuelUsedMl = fuel, coolant = coolant, interior = interior, outside = outside,
        starterMv = starterMv, boardMv = boardMv, pvW = pvW, yieldWh = yieldWh, climateStatus = climate, targetC = target,
        gap = gap, weight = weight, periodMs = period, remote = remote,
    )

    private fun statusOf(i: Int, patch: (ByteArray) -> Unit = {}): Status {
        @Suppress("UNCHECKED_CAST")
        val v = (Vectors.root["bleStatusV1"] as List<Map<String, Any?>>)[i]
        return assertNotNull(parseStatus(unhex(v["hex"] as String).also(patch)))
    }

    private fun rrec(valid: Boolean = true, phase: Int = 1, aggregate: Boolean = false, weight: Int = 1) = HistoryRecord(
        flags = 0, valid = valid, phase = phase, aggregate = aggregate, marker = false, anchor = false, anchorMs = null,
        powerRaw = 0, powerW = 0, fuelUsedMl = 0, interior = 18.0, outside = 5.0, weight = weight,
        starterMv = null, boardMv = null, pvW = null, yieldWh = null,
    )

    private fun dl(recvAt: Long, records: List<HistoryRecord>, n2: Int = 0, ageT2: Long = 480000) = HistoryDownload(
        HistoryHeader(3, 9, records.size, n2, 4000, ageT2, 10000, 240000), recvAt, records,
    )

    private fun remoteOf(t: Long, interior: Double? = 18.0) = mk(t, interior = interior, remote = true, period = 10000)

    @Test
    fun ringBufferCapsAtMaxSamplesAndRejectsOutOfOrderSamples() {
        val h = HistoryLog(HistoryOptions(maxSamples = 5))
        for (i in 0 until 8) assertTrue(h.add(mk(t0 + i * 5000)))
        assertEquals(5, h.size)
        assertEquals(t0 + 3 * 5000, h.samples()[0].tMs)
        assertFalse(h.add(mk(t0)))
    }

    @Test
    fun defaultCapacityCoversTwoHoursFullAndThirtyDaysPerMinute() {
        val o = HistoryOptions()
        assertTrue(o.maxSamples >= 1440 + 43200)
        assertEquals(30L * 24 * 3600000, o.maxMs)
    }

    @Test
    fun sinceReturnsSamplesAtOrAfterT() {
        val h = HistoryLog()
        for (i in 0 until 10) h.add(mk(t0 + i * 1000))
        assertEquals(6, h.since(t0 + 4000).size)
        assertEquals(0, h.since(t0 + 99999).size)
    }

    @Test
    fun compactKeepsTheLastTwoHoursFullAndAveragesOlderDataPerMinute() {
        val h = HistoryLog()
        val now = t0 + 5 * 3600000
        var t = now - 5 * 3600000
        while (t <= now) { h.add(mk(t, interior = if (t % 120000 < 60000) 10.0 else 20.0)); t += 5000 }
        val before = h.size
        h.compact(now)
        assertTrue(h.size < before / 2)
        val old = h.samples().filter { it.tMs < now - 2 * 3600000 }
        val recent = h.samples().filter { it.tMs >= now - 2 * 3600000 }
        assertEquals(2 * 3600000 / 5000 + 1, recent.size)
        assertTrue(old.size <= 3 * 60 + 1 && old.size >= 170)
        assertTrue(old.all { it.weight <= 12 })
        assertTrue(Math.abs(old[5].interior!! - 10) < 0.01 || Math.abs(old[5].interior!! - 20) < 0.01)
    }

    @Test
    fun compactDropsDataOlderThanThirtyDays() {
        val h = HistoryLog()
        val now = t0 + 40L * 24 * 3600000
        h.add(mk(now - 31L * 24 * 3600000)); h.add(mk(now - 3 * 3600000)); h.add(mk(now))
        h.compact(now)
        assertEquals(2, h.size)
    }

    @Test
    fun mergeIgnoresNullsInMeansAllNullStaysNullFuelTakesTheMaximum() {
        val m = mergeSamples(listOf(mk(t0, interior = null, outside = 4.0, fuel = 10, powerW = 1000), mk(t0 + 1000, interior = null, outside = 6.0, fuel = 40, powerW = 3000)))
        assertNull(m.interior)
        assertEquals(5.0, m.outside)
        assertEquals(2000, m.powerW)
        assertEquals(40, m.fuelUsedMl)
        assertEquals(2, m.weight)
        assertTrue(mergeSamples(listOf(mk(t0, gap = true), mk(t0 + 1000))).gap)
    }

    @Test
    fun mergeSolarBatteryAndPvAreWeightedMeansYieldIsTheMaximum() {
        val m = mergeSamples(listOf(
            mk(t0, boardMv = 13000, pvW = 100, yieldWh = 200, weight = 3), mk(t0 + 1000, boardMv = 14000, pvW = 0, yieldWh = 150),
            mk(t0 + 2000, boardMv = null, pvW = null, yieldWh = null),
        ))
        assertEquals(13.25, m.boardV)
        assertEquals(75, m.pvW)
        assertEquals(200, m.yieldWh)
        val none = mergeSamples(listOf(mk(t0), mk(t0 + 1000)))
        assertEquals(listOf(null, null, null), listOf(none.boardV, none.pvW, none.yieldWh))
    }

    @Test
    fun mergeTierPeriodIsTheLargestAndRemoteOnlyWhenEveryMemberIs() {
        assertEquals(240000, mergeSamples(listOf(mk(t0, remote = true, period = 10000), mk(t0 + 1, remote = true, period = 240000))).periodMs)
        assertFalse(mergeSamples(listOf(remoteOf(t0), mk(t0 + 1000))).remote)
        assertTrue(mergeSamples(listOf(remoteOf(t0), remoteOf(t0 + 1000))).remote)
    }

    @Test
    fun mergePhaseIsTheDominantByWeightAndTheLastTargetWins() {
        val m = mergeSamples(listOf(mk(t0, phase = 2, weight = 1, target = 20), mk(t0 + 1000, phase = 1, weight = 5), mk(t0 + 2000, phase = 2, weight = 1, target = 22)))
        assertEquals(1, m.phase)
        assertEquals(22, m.targetC)
    }

    @Test
    fun loadMergesStoredRowsWithSamplesRecordedMeanwhileSortedAndDeDuplicated() {
        val h = HistoryLog()
        h.add(mk(t0 + 20000))
        assertEquals(3, h.load(listOf(mk(t0), mk(t0 + 10000), mk(t0 + 20000, interior = 99.0))))
        assertEquals(listOf(t0, t0 + 10000, t0 + 20000), h.samples().map { it.tMs })
        assertEquals(99.0, h.samples()[2].interior, "the stored sample wins on the same time")
    }

    @Test
    fun recorderSamplesEvery5sAndAtOnceOnStateChange() {
        val r = HistoryRecorder()
        val a = statusOf(0)
        assertNotNull(r.offer(a, t0))
        assertNull(r.offer(a, t0 + 2000))
        assertNull(r.offer(a, t0))
        assertNotNull(r.offer(a, t0 + 5000))
        val heating = statusOf(1)
        assertNotNull(r.offer(heating, t0 + 5500), "phase or error change")
        assertNull(r.offer(heating, t0 + 8000))
        assertNotNull(r.offer(heating, t0 + 10600))
        assertNull(r.offer(null, t0 + 20000))
    }

    @Test
    fun recorderMarksTheFirstSampleAndTheFirstAfterMarkGapAsGap() {
        val r = HistoryRecorder()
        val a = statusOf(0)
        assertTrue(r.offer(a, t0)!!.gap)
        assertFalse(r.offer(a, t0 + 5000)!!.gap)
        r.markGap()
        assertTrue(r.offer(a, t0 + 10000)!!.gap)
        assertTrue(r.offer(a, t0 + 10000 + GAP_MS + 5000)!!.gap, "a long silence is a gap")
    }

    @Test
    fun fillPutsReceiverSamplesOnlyIntoGapsNeverOverOwnSamples() {
        val h = HistoryLog()
        val now = t0 + 60 * min
        var t = t0
        while (t <= t0 + 10 * min) { h.add(mk(t, gap = t == t0)); t += 5000 }
        t = t0 + 40 * min
        while (t <= now) { h.add(mk(t, gap = t == t0 + 40 * min)); t += 5000 }
        val own = h.size
        val remote = ArrayList<HistorySample>()
        t = t0
        while (t <= now) { remote.add(remoteOf(t, interior = 99.0)); t += 10000 }
        val n = h.fill(remote, now)
        assertTrue(n > 0 && n < remote.size)
        assertEquals(own + n, h.size)
        val all = h.samples()
        assertTrue(all.withIndex().all { (i, s) -> i == 0 || s.tMs > all[i - 1].tMs }, "strictly ordered")
        val ownS = all.filter { !it.remote }
        val rem = all.filter { it.remote }
        assertEquals(own, ownS.size)
        assertTrue(rem.all { it.tMs > t0 + 10 * min && it.tMs < t0 + 40 * min }, "only inside the gap")
        assertTrue(ownS.all { it.interior == 18.0 })
        assertEquals(n, h.remoteCount())
        assertEquals(0, h.fill(remote, now), "the same download again adds nothing")
    }

    @Test
    fun fillEmptyHistoryBeforeTheFirstOwnSampleOldAndFutureSamplesAreIgnored() {
        val now = t0 + 30 * min
        val remote = listOf(10, 20, 30).map { remoteOf(now - it * min) }
        val junk = remote + remoteOf(now - 31L * 24 * 3600000) + remoteOf(now + 5 * min)
        assertEquals(3, HistoryLog().fill(junk, now))
        val h = HistoryLog()
        h.add(mk(now - 5 * min, gap = true))
        assertEquals(3, h.fill(remote, now))
        assertFalse(h.samples().last().remote)
    }

    @Test
    fun gapFlagsNoGapBetweenReceiverDataAndAnOwnSampleRightAfterItGapWhenFarApart() {
        val now = t0 + 60 * min
        val h = HistoryLog()
        h.add(mk(now - 1000, gap = true))
        h.fill(historySamples(dl(now, listOf(rrec(), rrec(), rrec()))), now)
        assertEquals(listOf(true, false, false, false), h.samples().map { it.gap })
        val h2 = HistoryLog()
        h2.add(mk(now, gap = true))
        h2.fill(historySamples(dl(now - 10 * min, listOf(rrec(), rrec()))), now)
        assertEquals(listOf(true, false, true), h2.samples().map { it.gap })
    }

    @Test
    fun receiverSamplesSurviveCompactionAndRemoteOnlyWhenEveryMergedSampleHasIt() {
        val now = t0 + 5 * 3600000
        val h = HistoryLog()
        val rem = ArrayList<HistorySample>()
        var t = now - 4 * 3600000
        while (t < now - 3 * 3600000) { rem.add(remoteOf(t)); t += 10000 }
        h.fill(rem, now)
        h.compact(now)
        assertTrue(h.size < 100 && h.remoteCount() == h.size)
    }

    @Test
    fun lineBreaksFollowTheTierPeriodOnTheFilledHistory() {
        val now = t0 + 24 * 3600000
        val recs = List(20) { rrec(aggregate = true, weight = 24) } + List(6) { rrec() }
        val d = dl(now, recs, 20, 4000 + 60000 + 230000)
        val h = HistoryLog()
        assertEquals(26, h.fill(historySamples(d), now))
        assertEquals(listOf(true) + List(25) { false }, h.samples().map { it.gap })
        val holed = historySamples(dl(now, recs.take(4), 4, 40 * min)).toMutableList()
        holed[2] = holed[2].copy(tMs = holed[2].tMs + 2 * 240000)
        holed[3] = holed[3].copy(tMs = holed[3].tMs + 2 * 240000)
        val h2 = HistoryLog()
        h2.fill(holed, now)
        assertEquals(listOf(true, false, true, false), h2.samples().map { it.gap })
    }

    @Test
    fun csvHeaderGermanDecimalsEmptyCellsForUnknownValuesAndTheGapFlag() {
        val utc = ZoneId.of("UTC")
        val csv = historyCsv(
            listOf(mk(t0, interior = 18.25, coolant = null, gap = true, phase = 2, powerW = 4500, starterMv = 12345)),
            zone = utc, phaseText = listOf("?", "Aus", "Heizt"),
        )
        val lines = csv.trim().split("\r\n")
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("Zeit;Phase;Phase_Text;Leistung_W"))
        val c = lines[1].split(";")
        assertEquals(lines[0].split(";").size, c.size)
        assertEquals("2026-01-01 12:00:00", c[0])
        assertEquals("Heizt", c[2]); assertEquals("4500", c[3])
        assertEquals("", c[5], "coolant unknown stays empty")
        assertEquals("18,3", c[6])
        assertEquals("12,35", c[8])
        assertEquals("1", c[11])
        assertTrue(historyCsv(emptyList(), decimal = '.').startsWith("Zeit"))
        assertTrue(historyCsv(emptyList(), header = listOf("a", "b")).startsWith("a;b"))
    }

    @Test
    fun csvHasTheThreeSolarColumnsAtTheEnd() {
        val csv = historyCsv(listOf(mk(t0, boardMv = 13456, pvW = 87, yieldWh = 412), mk(t0 + 1000)), zone = ZoneId.of("UTC"))
        val lines = csv.trim().split("\r\n")
        val head = lines[0].split(";")
        assertEquals(listOf("Luecke", "Boardbatterie_V", "Solar_PV_W", "Solar_Ertrag_Wh"), head.takeLast(4))
        val a = lines[1].split(";")
        val b = lines[2].split(";")
        assertEquals(head.size, a.size)
        assertEquals(listOf("13,46", "87", "412"), a.takeLast(3))
        assertEquals(listOf("", "", ""), b.takeLast(3))
    }
}
