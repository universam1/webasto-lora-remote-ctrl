package webasto.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Mirrors pwa/test/receiver_history.test.js, the history cases of pwa/test/history.test.js and pwa/test/charts.test.js.
class HistoryTest {
    private val min = 60000L
    private val t0 = 1767268800000L // 2026-01-01 12:00:00 UTC

    private fun h(s: String) = unhex(s.replace(" ", ""))

    // header: ver 1, cmd 9, total 3, n2 1, ageT1 4000 ms, ageT2 125000 ms, 10 s, 240 s (4 min buckets), 8 bytes
    private val hdr = "00 00 01 09 0300 0100 a00f0000 48e80100 0a f0 08"
    // heating aggregate (raw 4, 12 ml, 21.5 C, -1.5 C, weight 6 of 12) | invalid | off, -3.2 C, outside unknown
    private val data = "01 01 1a 04 0c00 d700 4d 06   00 00 0000 0080 ff 00   09 00 0000 e0ff ff 01"
    private val end = "02 02 0200 0300 00"

    private fun feed(r: HistoryReader, s: String, now: Long = 0) = r.feed(h(s), now)
    private fun error(f: HistoryFeed) = assertIs<HistoryFeed.Error>(f).reason

    @Test
    fun historyGetEncodesMaxAgeLittleEndian() {
        assertEquals("07052c01", hex(Commands.historyGet(5, 300)))
        assertEquals("07050000", hex(Commands.historyGet(5)))
        assertEquals("0705ffff", hex(Commands.historyGet(5, 99999)))
        assertEquals("07050000", hex(Commands.historyGet(5, -3)))
        assertEquals(9, CmdResult.LOW_MEMORY)
    }

    @Test
    fun readerReassemblesHeaderDataAndEnd() {
        val r = HistoryReader()
        assertIs<HistoryFeed.More>(feed(r, hdr, 1000))
        assertIs<HistoryFeed.More>(feed(r, data, 1001))
        assertIs<HistoryFeed.Done>(feed(r, end, 1002))
        val d = assertNotNull(r.result())
        val hd = d.header
        assertEquals(listOf(3L, 1L, 4000L, 125000L, 10000L, 240000L, 1000L),
            listOf(hd.total.toLong(), hd.n2.toLong(), hd.ageT1Ms, hd.ageT2Ms, hd.periodT1Ms, hd.periodT2Ms, d.recvAtMs))
        val (a, b, c) = d.records
        assertEquals(listOf(true, 2, true, 4, 12, 21.5, -1.5, 6), listOf(a.valid, a.phase, a.aggregate, a.powerRaw, a.fuelUsedMl, a.interior, a.outside, a.weight))
        assertEquals(83, a.powerW)
        assertFalse(b.valid)
        assertEquals(listOf(true, 1, -3.2, null), listOf(c.valid, c.phase, c.interior, c.outside))
    }

    @Test
    fun readerDetectsLostReorderedAndCutShortData() {
        var r = HistoryReader(); feed(r, hdr)
        assertEquals("packet missing", error(feed(r, "01 02 " + data.substring(6))))
        r = HistoryReader(); feed(r, hdr); feed(r, data)
        assertEquals("incomplete", error(feed(r, "02 02 0200 0200 00")))
        r = HistoryReader(); feed(r, hdr); feed(r, data)
        assertEquals("aborted by the receiver", error(feed(r, "02 02 0200 0300 01")))
        r = HistoryReader()
        assertEquals("packet missing", error(feed(r, data)), "data first: the sequence number is 1, not 0")
        r = HistoryReader()
        assertEquals("header missing", error(feed(r, "01 00 " + data.substring(6))))
        r = HistoryReader()
        assertEquals("format not supported", error(feed(r, hdr.replace("00 00 01", "00 00 03"))))
        r = HistoryReader(); feed(r, hdr)
        assertEquals("invalid packet", error(feed(r, "01 01 aabb")))
        assertEquals("packet too short", error(HistoryReader().feed(byteArrayOf(0), 0)))
        r = HistoryReader(); feed(r, hdr)
        assertEquals("invalid header", error(feed(r, hdr.replace("00 00 01", "00 01 01"))), "second header")
        assertEquals("invalid header", error(HistoryReader().feed(h("00 00 01 09 0300 0100"), 0)), "short header")
        assertEquals("invalid header", error(HistoryReader().feed(h(hdr.replace("0300 0100", "0100 0200")), 0)), "n2 above total")
        assertNull(HistoryReader().result())
    }

    private fun rrec(
        valid: Boolean = true, phase: Int = 1, aggregate: Boolean = false, powerW: Int = 0, fuel: Int = 0,
        interior: Double? = 18.0, outside: Double? = 5.0, weight: Int = 1,
        starterMv: Int? = null, boardMv: Int? = null, pvW: Int? = null, yieldWh: Int? = null,
    ) = HistoryRecord(
        flags = 0, valid = valid, phase = phase, aggregate = aggregate, marker = false, anchor = false, anchorMs = null,
        powerRaw = 0, powerW = powerW, fuelUsedMl = fuel, interior = interior, outside = outside, weight = weight,
        starterMv = starterMv, boardMv = boardMv, pvW = pvW, yieldWh = yieldWh,
    )

    private fun marker(anchorMs: Long? = null) = HistoryRecord(
        flags = 0x20, valid = false, phase = 0, aggregate = false, marker = true, anchor = anchorMs != null, anchorMs = anchorMs,
        powerRaw = 0, powerW = 0, fuelUsedMl = 0, interior = null, outside = null, weight = 0,
        starterMv = null, boardMv = null, pvW = null, yieldWh = null,
    )

    private fun dl(recvAt: Long, records: List<HistoryRecord>, n2: Int = 0, ageT2: Long = 480000) = HistoryDownload(
        HistoryHeader(3, 9, records.size, n2, 4000, ageT2, 10000, 240000), recvAt, records,
    )

    @Test
    fun timesFollowFromTheAgeGapsAtTheStartAndAfterInvalidSlots() {
        val now = t0 + 10 * min
        val s = historySamples(dl(now, listOf(rrec(), rrec(), rrec(valid = false), rrec(interior = null), rrec(phase = 2, powerW = 80, fuel = 5))))
        assertEquals(4, s.size)
        assertEquals(now - 4000, s[3].tMs)
        assertEquals(now - 14000, s[2].tMs)
        assertEquals(now - 44000, s[0].tMs)
        assertEquals(listOf(true, false, true, false), s.map { it.gap })
        assertNull(s[2].interior)
        assertEquals(80, s[3].powerW)
        for (x in s) { assertNull(x.coolant); assertNull(x.climateStatus); assertNull(x.targetC); assertTrue(x.remote) }
    }

    @Test
    fun tier2BucketsAreCentredWeightBecomesNAndUnknownPhaseHidesPower() {
        val now = t0 + 60 * min
        val s = historySamples(dl(now, listOf(
            rrec(aggregate = true, weight = 24), rrec(aggregate = true, weight = 24, phase = 0, powerW = 50, fuel = 9), rrec()), 2))
        assertEquals(now - 480000 + 115000, s[1].tMs, "bucket began 480 s ago, centre = start + (240 s - 10 s) / 2")
        assertEquals(s[1].tMs - 240000, s[0].tMs)
        assertEquals(24, s[0].weight)
        assertEquals(listOf(240000L, 10000L), listOf(s[0].periodMs, s[2].periodMs))
        assertNull(s[1].powerW)
        assertNull(s[1].fuelUsedMl)
    }

    @Test
    fun earlierRunsAreDatedByTheirAnchorsAnUndatedRunIsLeftOut() {
        val now = t0 + 600 * min
        val e = 1700000000000L
        fun b(interior: Double) = rrec(aggregate = true, weight = 24, interior = interior)
        val recs = listOf(
            marker(), b(10.0), marker(e + 240000), b(11.0), b(12.0), // run 1: the anchor says bucket 1 starts at E + 4 min
            marker(), b(20.0), b(21.0),                              // run 2 without anchor
            marker(), b(30.0), b(31.0), rrec(interior = 40.0),       // current run
        )
        val s = historySamples(dl(now, recs, 11, 480000))
        assertEquals(listOf(10.0, 11.0, 12.0, 30.0, 31.0, 40.0), s.map { it.interior })
        assertEquals(e + 115000, s[0].tMs)
        assertEquals(e + 240000 + 115000, s[1].tMs)
        assertEquals(s[1].tMs + 240000, s[2].tMs)
        assertEquals(now - 480000 + 115000, s[4].tMs, "newest bucket of the current run: ageT2")
        assertEquals(s[4].tMs - 240000, s[3].tMs)
        assertEquals(listOf(true, false, false, true, false, false), s.map { it.gap })
    }

    @Test
    fun noBucketOfTheCurrentRunInTheStream() {
        val s = historySamples(dl(t0 + 60 * min, listOf(marker(), rrec(aggregate = true, interior = 5.0), marker(), rrec()), 3, HISTORY_AGE_NONE))
        assertEquals(1, s.size)
        assertEquals(18.0, s[0].interior, "only the tier 1 record: the first run has no anchor")
    }

    @Test
    fun version2WithMarkersAndAnchors() {
        val r = HistoryReader()
        assertIs<HistoryFeed.More>(feed(r, "00 00 02 09 0200 0200 a00f0000 ffffffff 0a f0 08"))
        assertIs<HistoryFeed.More>(feed(r, "01 01 20 00 0000 0000 ff 00   60 00 3d2c 1b6a ff 00"))
        assertIs<HistoryFeed.Done>(feed(r, "02 02 0200 0200 00"))
        val (a, b) = assertNotNull(r.result()).records
        assertEquals(listOf(true, false, false), listOf(a.marker, a.anchor, a.valid))
        assertEquals(listOf(true, true, 0x6A1B2C3DL * 1000), listOf(b.marker, b.anchor, b.anchorMs))
        assertEquals(HISTORY_AGE_NONE, r.result()!!.header.ageT2Ms)
    }

    // ---- format version 3: 16 byte records ----
    private val hdr3 = "00 00 03 09 0300 0100 a00f0000 48e80100 0a f0 10"
    // off: starter 12.6 V, board 13.25 V, PV 87 W, yield 412 Wh | heating aggregate, unknown solar | marker (RunStart)
    private val rec3a = "09 00 0000 8f00 55 01  3831 c233 5700 9c01"
    private val rec3b = "1a 04 0c00 d700 4d 06  0000 0000 ffff ffff"
    private val rec3m = "20 00 0000 0080 ff 00  0000 0000 ffff ffff"

    @Test
    fun version3HeaderWithSixteenByteRecordsAndSolarValues() {
        val r = HistoryReader()
        assertIs<HistoryFeed.More>(feed(r, hdr3, 1000))
        assertIs<HistoryFeed.More>(feed(r, "01 01 $rec3a $rec3b $rec3m", 1001))
        assertIs<HistoryFeed.Done>(feed(r, "02 02 0200 0300 00", 1002))
        val d = assertNotNull(r.result())
        assertEquals(3, d.header.version)
        val (a, b, m) = d.records
        assertEquals(listOf(true, 1, 14.3, 2.5, 12.6, 13.25, 87, 412), listOf(a.valid, a.phase, a.interior, a.outside, a.starterV, a.boardV, a.pvW, a.yieldWh))
        assertEquals(listOf(2, true, 12, 21.5, null, null, null, null), listOf(b.phase, b.aggregate, b.fuelUsedMl, b.interior, b.starterV, b.boardV, b.pvW, b.yieldWh))
        assertTrue(m.marker); assertFalse(m.anchor); assertFalse(m.valid)
    }

    @Test
    fun partialSixteenByteRecordAndEightByteRecordsAreErrors() {
        var r = HistoryReader(); feed(r, hdr3)
        assertEquals("invalid packet", error(feed(r, "01 01 $rec3a aabbccdd")))
        r = HistoryReader(); feed(r, hdr3)
        assertEquals("invalid packet", error(feed(r, "01 01 " + data.substring(6))), "three 8 byte records = 24 bytes, no multiple of 16")
    }

    @Test
    fun anchorMarkerKeepsItsTime() {
        val r = HistoryReader(); feed(r, hdr3)
        feed(r, "01 01 60 00 80f0fa02 ff 00  0000 0000 ffff ffff")
        val a = assertNotNull(r.result()).records[0]
        assertEquals(listOf(true, true, 0x02faf080L * 1000), listOf(a.marker, a.anchor, a.anchorMs))
    }

    @Test
    fun versions1And2Parse8ByteRecordsUnknownPairsAreRejected() {
        for (ok in listOf("01", "02")) {
            val r = HistoryReader()
            assertIs<HistoryFeed.More>(feed(r, hdr.replace("00 00 01", "00 00 $ok")), "version $ok")
            assertIs<HistoryFeed.More>(feed(r, data))
            assertIs<HistoryFeed.Done>(feed(r, end))
            val rec = r.result()!!.records[0]
            assertEquals(listOf(null, null, null, null), listOf(rec.starterV, rec.boardV, rec.pvW, rec.yieldWh))
        }
        fun bad(s: String) = assertEquals("format not supported", error(HistoryReader().feed(h(s), 0)))
        bad(hdr.replace("00 00 01", "00 00 09"))
        bad(hdr.replace("00 00 01", "00 00 03"))   // v3 with 8 bytes
        bad(hdr3.replace("00 00 03", "00 00 02"))  // v2 with 16 bytes
        bad(hdr3.replace("00 00 03", "00 00 04"))
        bad(hdr.replace("0a f0 08", "0a f0 10"))   // v1 with 16 bytes
    }

    @Test
    fun recordSizeArgumentSelectsTheLayout() {
        val b = h(rec3a)
        assertEquals(13.25, parseHistoryRecord(b, 0, 16).boardV)
        assertNull(parseHistoryRecord(b, 0).boardV)
        assertNull(parseHistoryRecord(b, 0, 8).starterV)
    }

    @Test
    fun v3RecordsGiveStarterBoardAndSolarFieldsEightByteRecordsKeepThemNull() {
        val now = t0 + 10 * min
        val s = historySamples(dl(now, listOf(
            rrec(starterMv = 12600, boardMv = 13200, pvW = 40, yieldWh = 100), rrec(), rrec())))
        assertEquals(listOf(12.6, 13.2, 40, 100), listOf(s[0].starterV, s[0].boardV, s[0].pvW, s[0].yieldWh))
        assertEquals(listOf(null, null, null, null), listOf(s[1].starterV, s[1].boardV, s[1].pvW, s[1].yieldWh))
    }

    @Test
    fun lineBreakRuleFollowsTheTierPeriod() {
        assertEquals(GAP_MS.toDouble(), gapLimitMs(0, 0))
        assertEquals(2.5 * 240000, gapLimitMs(240000, 0))
        assertEquals(GAP_MS.toDouble(), gapLimitMs(10000, 10000))
        val bk = 240000L
        val d = (0 until 4).map { ChartPoint(it * bk, 1.0, periodMs = bk) }
        assertEquals(1, chartSegments(d).size, "4 min buckets are one line")
        assertEquals(4, chartSegments(d.map { ChartPoint(it.tMs, 1.0) }).size, "without a period every point stands alone")
        assertEquals(2, chartSegments(d.take(3) + ChartPoint(6 * bk, 1.0, periodMs = bk)).size, "a hole of 3 periods still breaks")
        // own samples: 160 s of silence is a gap
        val a = HistorySample(t0); val b = HistorySample(t0 + 160000)
        assertTrue(isGap(a, b))
        // heating bands do not break between 4 min buckets
        val heat = historySamples(dl(t0 + 24 * 3600000L, listOf(
            rrec(phase = 2, aggregate = true, weight = 24), rrec(phase = 2, aggregate = true, weight = 24), rrec(phase = 1, aggregate = true, weight = 24)), 3))
        val bands = heatingBands(heat)
        assertEquals(1, bands.size)
        assertContentEquals(longArrayOf(heat[0].tMs, heat[2].tMs), bands[0])
    }

    // ---- pwa/history.js: fuelRuns, bands, fromStatus ----
    private fun series(vararg spec: Pair<Int, Int>) = spec.mapIndexed { i, p -> HistorySample(t0 + i * min, phase = p.first, fuelUsedMl = p.second) }

    @Test
    fun fuelRunsSumTheMaximaOfEachRun() {
        val r = fuelRuns(series(1 to 0, 2 to 10, 2 to 120, 2 to 300, 3 to 310, 1 to 310, 1 to 310, 2 to 5, 2 to 90, 2 to 200, 1 to 200))
        assertEquals(listOf(310, 200), r.runs.map { it.ml })
        assertEquals(510, r.totalMl)
    }

    @Test
    fun fuelRunsHeldCounterWithoutHeatingIsNoRunAndSplitsAtHeatingStart() {
        val none = fuelRuns(series(1 to 250, 1 to 250, 1 to 250))
        assertEquals(0, none.runs.size); assertEquals(0, none.totalMl)
        assertEquals(2, fuelRuns(series(2 to 100, 2 to 150, 1 to 150, 1 to 150, 2 to 160, 2 to 200, 1 to 200)).runs.size)
    }

    @Test
    fun fuelRunsIgnoreUnknownCounters() {
        val s = series(2 to 10, 2 to 50, 2 to 90).toMutableList()
        s[1] = HistorySample(s[1].tMs, phase = 2, fuelUsedMl = null)
        assertEquals(90, fuelRuns(s).totalMl)
        val e = fuelRuns(emptyList())
        assertEquals(0, e.runs.size); assertEquals(0, e.totalMl)
    }

    @Test
    fun bandsCoverHeatingIntervalsAndBreakAtGaps() {
        val s = series(1 to 0, 2 to 1, 2 to 2, 1 to 2, 2 to 1, 2 to 2)
        val b = heatingBands(s)
        assertEquals(2, b.size)
        assertContentEquals(longArrayOf(t0 + min, t0 + 3 * min), b[0])
        assertContentEquals(longArrayOf(t0 + 4 * min, t0 + 5 * min), b[1])
        val g = series(2 to 1, 2 to 2, 2 to 3).let { listOf(it[0], it[1], HistorySample(it[2].tMs, phase = 2, fuelUsedMl = 3, gap = true)) }
        assertEquals(2, heatingBands(g).size)
    }

    private fun statusOf(i: Int, patch: (ByteArray) -> Unit = {}): Status {
        @Suppress("UNCHECKED_CAST")
        val v = (Vectors.root["bleStatusV1"] as List<Map<String, Any?>>)[i]
        return assertNotNull(parseStatus(unhex(v["hex"] as String).also(patch)))
    }

    @Test
    fun ownSampleFromStatus() {
        val unknown = historySampleOf(statusOf(1) { it[1] = 0x00 }, t0) // phase 0
        assertNull(unknown.powerW); assertNull(unknown.fuelUsedMl)
        assertNull(historySampleOf(statusOf(0), t0).targetC, "no climate session")
        val s = historySampleOf(statusOf(1), t0)
        assertEquals(20, s.targetC)
        assertEquals(4989, s.powerW)
        assertEquals(87, s.pvW); assertEquals(412, s.yieldWh)
        assertEquals(13.52, s.boardV); assertEquals(13.15, s.starterV)
        val n = historySampleOf(statusOf(1) { it[43] = 0; it[44] = 0 }, t0)
        assertEquals(listOf(null, null, null), listOf(n.boardV, n.pvW, n.yieldWh))
        assertFalse(historySampleOf(statusOf(0), t0).remote)
    }

    // ---- pwa/charts.js ----
    @Test
    fun segmentsBreakAtNullGapFlagAndLongGaps() {
        val d = listOf(
            ChartPoint(0, 1.0), ChartPoint(5000, 2.0), ChartPoint(10000, null), ChartPoint(15000, 3.0),
            ChartPoint(20000, 4.0, gap = true), ChartPoint(25000, 5.0), ChartPoint(400000, 6.0),
        )
        assertEquals(listOf(2, 1, 2, 1), chartSegments(d, 150000).map { it.size })
    }

    @Test
    fun bucketizeAveragesKeepsUnknownBucketsNullAndGapFlags() {
        val d = listOf(ChartPoint(0, 10.0), ChartPoint(1000, 20.0), ChartPoint(2000, null), ChartPoint(3000, null), ChartPoint(4000, 7.0, gap = true))
        val b = bucketize(d, 0, 5000, 5)
        val b2 = bucketize(d, 0, 5000, 2)
        assertEquals(5, b.size)
        assertEquals(listOf(15.0, null, 7.0), b2.map { it.v })
        assertNull(b[2].v)
        assertTrue(b[4].gap)
    }

    @Test
    fun bucketizeKeepsTheLargestPeriod() {
        val bk = 240000L
        val b = bucketize(listOf(ChartPoint(0, 1.0, periodMs = bk), ChartPoint(10, 2.0), ChartPoint(600, 3.0)), 0, 1000, 2)
        assertEquals(listOf(bk, 0L), b.map { it.periodMs })
        assertEquals(1.5, b[0].v)
    }

    @Test
    fun historyRequestAgeFollowsTheLastOwnSample() {
        val now = t0
        assertEquals(0, Commands.historyMaxAgeMin(null, now))
        assertEquals(12, Commands.historyMaxAgeMin(now - 10 * min + 1, now), "10 min rounded up plus 2")
        assertEquals(30 * 24 * 60, Commands.historyMaxAgeMin(now - 90L * 24 * 60 * min, now), "capped at the 30 days the app keeps")
    }
}
