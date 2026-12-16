package webasto.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Mirrors the encodeCommand, result, info, TX power, update, console and status cases of pwa/test/parser.test.js,
// and the log view of pwa/app.js.
class OpsTest {
    @Suppress("UNCHECKED_CAST")
    private val vectors = Vectors.root["bleStatusV1"] as List<Map<String, Any?>>

    private fun status(i: Int = 1, len: Int = 53) = assertNotNull(parseStatus(unhex(vectors[i]["hex"] as String).copyOf(len)))

    // hand-built buffer as statusBytes() in the PWA test: interior INT16_MIN, TX power byte
    private fun statusBytes(len: Int, tx: Int = 0) = ByteArray(len).also {
        it[0] = 1; it[10] = 0x00; it[11] = 0x80.toByte()
        if (len > 34) it[34] = tx.toByte()
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun commandVectors() {
        for (c in Vectors.root["commands"] as List<Map<String, Any?>>) {
            val id = (c["cmdId"] as Long).toInt()
            val b = when ((c["op"] as Long).toInt()) {
                Proto.OP_HEAT -> Commands.heat(id)
                Proto.OP_STOP -> Commands.stop(id)
                Proto.OP_CLIMATE_SET -> Commands.climateSet(id, 20, 120)
                Proto.OP_CLIMATE_OFF -> Commands.climateOff(id)
                Proto.OP_QUERY -> Commands.query(id)
                else -> error("op not mapped: ${c["name"]}")
            }
            assertEquals(c["hex"], hex(b), c["name"] as String)
        }
    }

    @Test
    fun climateSetClampsAndEncodesLittleEndian() {
        assertEquals("030918e001", hex(Commands.climateSet(9, 30, 480)))
        assertEquals("03090a0a00", hex(Commands.climateSet(9, 5, 10)))
        // duration 10..480 like the firmware (ble_cmd.h), target 10..24
        assertEquals("03090a0a00", hex(Commands.climateSet(9, 5, 0)))
        assertEquals("03090a0a00", hex(Commands.climateSet(9, 5, 4)))
        assertEquals("03090ae001", hex(Commands.climateSet(9, 5, 4000)))
        assertEquals("030918e001", hex(Commands.climateSet(9, 99, 999999)))
        assertEquals("03090a0a00", hex(Commands.climateSet(9, 5, -3)))
    }

    @Test
    fun txPowerEncodesDbmAndAutoAsZero() {
        for (d in listOf(2, 10, 14, 20)) assertEquals("0609" + "%02x".format(d), hex(Commands.txPower(9, d)))
        assertEquals("060900", hex(Commands.txPowerAuto(9)))
        for (d in listOf(1, 21, 0, -1, 256)) assertFailsWith<IllegalArgumentException>("$d") { Commands.txPower(1, d) }
        assertEquals(listOf(2, 20, 10, 10), listOf(Commands.TX_DBM_MIN, Commands.TX_DBM_MAX, Commands.TX_DBM_DEFAULT, Commands.TX_DBM_LEGAL))
    }

    @Test
    fun simpleOpsKeepTheirBytes() {
        assertEquals("0504", hex(Commands.query(4)))
        assertEquals("0104", hex(Commands.heat(4)))
        assertEquals("3309", hex(Commands.update(9)))
        assertEquals("33c8", hex(Commands.update(200)))
        assertEquals("2006", hex(Commands.tripsGet(6)))
        assertFailsWith<IllegalArgumentException> { Commands.update(0) }
        assertFailsWith<IllegalArgumentException> { Commands.heat(256) }
    }

    @Test
    fun consoleCarriesTheAsciiCommand() {
        assertEquals("3709" + hex("can wake".toByteArray()), hex(Commands.console(9, "can wake")))
        assertEquals("3709" + hex("status".toByteArray()), hex(Commands.console(9, "  STATUS \n")), "normalised like the firmware")
        assertEquals("3709" + hex("can wake".toByteArray()), hex(Commands.console(9, "Can   Wake")))
        assertEquals("update", Commands.normalizeConsole("update"))
        assertEquals("txpower 10", Commands.normalizeConsole("txpower 10"), "the firmware takes digits, the PWA regex does not")
        assertEquals("txpower auto", Commands.normalizeConsole("TxPower auto"))
        assertFailsWith<IllegalArgumentException> { Commands.console(9, "a;b") }
        assertFailsWith<IllegalArgumentException> { Commands.console(9, "") }
        for (bad in listOf("sleep", "can wake now", "txpower", "txpower 1 2", "txpower x1", "status;", "a".repeat(40))) assertNull(Commands.normalizeConsole(bad), bad)
    }

    @Test
    fun resultStagesAndReasons() {
        val r = parseResult(unhex("07030100"))!!
        assertTrue(r.final && r.done && !r.failed)
        assertFalse(parseResult(unhex("07010000"))!!.final)
        assertTrue(parseResult(unhex("07040800"))!!.let { it.final && it.failed && it.result == CmdResult.TIMEOUT })
        assertNull(parseResult(unhex("0703")))
        val stages = listOf(parseResult(unhex("01000000"))!!.queued, parseResult(unhex("01010000"))!!.sent, parseResult(unhex("01020000"))!!.acked)
        assertEquals(listOf(true, true, true), stages)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), listOf(
            CmdResult.PENDING, CmdResult.OK, CmdResult.OK_UNCONFIRMED, CmdResult.NOT_ADOPTED, CmdResult.UNSUPPORTED,
            CmdResult.BUSY, CmdResult.NO_BUS, CmdResult.BUS_OFF, CmdResult.TIMEOUT, CmdResult.LOW_MEMORY))
        assertEquals(42, parseResult(unhex("01032a00"))!!.result, "unknown codes are kept")
    }

    @Test
    fun updateOutcomes() {
        fun o(stage: Int, result: Int) = updateOutcome(CommandResult(1, stage, result, 0))
        assertEquals(UpdateOutcome.RUNNING, o(Stage.QUEUED, 0))
        assertEquals(UpdateOutcome.INSTALLED, o(Stage.DONE, 1))
        assertEquals(UpdateOutcome.UP_TO_DATE, o(Stage.FAILED, 3))
        assertEquals(UpdateOutcome.BUSY, o(Stage.FAILED, 5))
        assertEquals(UpdateOutcome.NO_NETWORK, o(Stage.FAILED, 4))
        assertEquals(UpdateOutcome.TIMEOUT, o(Stage.FAILED, 8))
        assertEquals(UpdateOutcome.FAILED, o(Stage.FAILED, 9))
        assertEquals(UpdateOutcome.OTHER, o(Stage.FAILED, 1), "a code that is only special for DONE")
        assertEquals(UpdateOutcome.OTHER, o(Stage.FAILED, 200))
        assertEquals(UpdateOutcome.OTHER, o(Stage.DONE, 3), "DONE with another code is generic")
        assertEquals(300000L, Timing.UPDATE_TIMEOUT_MS)
        assertEquals(25000L, Timing.CMD_TIMEOUT_MS)
    }

    @Test
    fun infoParsing() {
        val i = assertNotNull(parseInfo(byteArrayOf(1, 1, 0, 0x76, 0x35)))
        assertEquals("Sender", i.roleName)
        assertEquals("CAN", i.transportName)
        assertEquals("v5", i.fw)
        assertTrue(i.isSender && !i.isReceiver)
        val rx = assertNotNull(parseInfo(byteArrayOf(1, 0, 1) + "2.15.1".toByteArray()))
        assertTrue(rx.isReceiver)
        assertEquals("W-BUS", rx.transportName)
        assertEquals("none", assertNotNull(parseInfo(byteArrayOf(1, 1, 2))).transportName)
        assertEquals("?", assertNotNull(parseInfo(byteArrayOf(1, 7, 9))).roleName)
        assertEquals(1, rx.version)
        assertNull(parseInfo(byteArrayOf(2, 0, 0)))
        assertNull(parseInfo(byteArrayOf(1, 0)))
    }

    @Test
    fun plainProfileVersion() {
        assertTrue(isCompatibleProfile(byteArrayOf(2)))
        assertFalse(isCompatibleProfile(byteArrayOf(1)))
        assertFalse(isCompatibleProfile(ByteArray(0)))
    }

    @Test
    fun txPowerHelpers() {
        val want = mapOf(2 to "1,6", 5 to "3,2", 6 to "4,0", 4 to "2,5", 8 to "6,3", 10 to "10", 12 to "16", 14 to "25", 16 to "40", 18 to "63", 20 to "100")
        for ((d, t) in want) assertEquals(t, Commands.txMilliwattText(d), "$d dBm")
        assertEquals("1.6", Commands.txMilliwattText(2, '.'))
        assertTrue(Math.abs(Commands.txMilliwatt(20) - 100) < 1e-9)
    }

    @Test
    fun txControlStates() {
        val s = txControlState(10, null, connected = true, busy = false)
        assertEquals(listOf(10, false, false, false), listOf(s.value, s.canSet, s.needsConfirm, s.aboveLegal))
        assertEquals(listOf(listOf(2, false, false, false), listOf(10, true, false, false), listOf(20, false, false, true)),
            s.chips.map { listOf(it.dbm, it.pressed, it.disabled, it.needsConfirm) })
        val p = txControlState(10, 14, true, false)
        assertEquals(listOf(14, true, true, true), listOf(p.value, p.canSet, p.needsConfirm, p.aboveLegal))
        assertFalse(txControlState(10, 11, true, true).canSet)
        val off = txControlState(10, null, false, false)
        assertTrue(off.disabled && off.chips.all { it.disabled && !it.pressed })
        val old = txControlState(null, null, true, false)
        assertEquals(10, old.value); assertNull(old.current)
        assertTrue(old.chips.all { !it.pressed && !it.disabled })
        assertTrue(old.canSet)
        assertEquals(20, txControlState(20, 99, true, false).value)
        val a = txControlState(10, null, true, false, auto = true)
        assertTrue(a.auto && a.autoPressed && !a.autoDisabled)
        assertTrue(a.chips.all { !it.pressed }, "10 dBm is the current level but not the setting")
        assertTrue(a.canSet)
        val f = txControlState(10, null, true, false, auto = false)
        assertTrue(!f.autoPressed && f.chips[1].pressed)
        val aOff = txControlState(10, null, false, false, auto = true)
        assertTrue(aOff.autoDisabled && !aOff.autoPressed)
    }

    @Test
    fun txStatusFields() {
        assertNull(parseStatus(statusBytes(34))!!.txDbm)
        for (d in listOf(2, 10, 20)) assertEquals(d, parseStatus(statusBytes(35, d))!!.txDbm)
        for (d in listOf(0, 1, 21, 255)) assertNull(parseStatus(statusBytes(35, d))!!.txDbm, "$d")
        assertEquals(14, parseStatus(statusBytes(36, 14))!!.txDbm)
        assertNull(parseStatus(statusBytes(33)))
        val b = statusBytes(43, 15)
        assertEquals(false, parseStatus(b)!!.txAuto)
        b[41] = 0x80.toByte()
        val s = parseStatus(b)!!
        assertEquals(true, s.txAuto); assertEquals(15, s.txDbm)
        assertFalse(s.auxHeater); assertNull(s.reverseGear)
        assertNull(parseStatus(statusBytes(41, 15))!!.txAuto)
        assertNull(parseStatus(statusBytes(35, 15))!!.txAuto)
    }

    @Test
    fun linkAgeAndPhaseHelpers() {
        val b = unhex(vectors[1]["hex"] as String)
        b[31] = 255.toByte()
        b[27] = 0; b[28] = 0; b[25] = 0; b[26] = 0
        var s = parseStatus(b)!!
        assertTrue(s.linkAgeSaturated)
        assertEquals(0, s.durationMin); assertEquals(0, s.remainingMin)
        b[31] = 254.toByte()
        s = parseStatus(b)!!
        assertFalse(s.linkAgeSaturated)
        assertFalse(status(1).auxRunning)
        assertTrue(status(3).auxRunning)
        assertFalse(status(0).auxRunning)
        assertTrue(status(1).hasSolar)
        assertFalse(status(2).hasSolar)
        assertEquals(Phase.HEATING, status(1).phase)
        assertEquals(ClimateState.HEATER_RUNNING, status(1).climateStatus)
        assertEquals(Gear.NONE, status(0).gear)
        assertEquals(ErrorCode.HEATER_DEFECT, status(2).errorCode)
    }

    @Test
    fun solarStateCodesAreKnown() {
        assertEquals(SolarState.FLOAT, status(1).solar!!.state)
        assertTrue(status(1).solar!!.state in SolarState.KNOWN)
        assertFalse(77 in SolarState.KNOWN)
    }

    @Test
    fun staleness() {
        assertTrue(isStale(null))
        assertTrue(isStale(30001))
        assertFalse(isStale(30000))
    }

    // ---- log view ----
    @Test
    fun logLinesSplitAcrossNotificationsAndKeepAPartialLine() {
        val log = LogStream()
        assertEquals(listOf("[can] a", "[ctrl] b"), log.push("[can] a\n[ctrl] b\n[po".toByteArray()))
        assertEquals(emptyList(), log.push("wer] c".toByteArray()))
        assertEquals(listOf("[power] c"), log.push("\n".toByteArray()))
        assertEquals(listOf("[can] a", "[ctrl] b", "[power] c"), log.lines())
    }

    @Test
    fun logKeepsTheLast500Lines() {
        val log = LogStream()
        log.push((1..600).joinToString("") { "[log] $it\n" }.toByteArray())
        assertEquals(500, log.lines().size)
        assertEquals("[log] 101", log.lines().first())
        assertEquals("[log] 600", log.lines().last())
    }

    @Test
    fun logFilterMatchesTagPrefixOrContent() {
        val log = LogStream()
        log.push("[can] frame\n[ctrl] state can\n[power] x\n".toByteArray())
        assertEquals(3, log.filtered("").size)
        assertEquals(listOf("[can] frame", "[ctrl] state can"), log.filtered("can"))
        assertEquals(listOf("[power] x"), log.filtered(" POWER "))
        assertEquals(listOf("[ctrl] state can"), log.filtered("[ctrl"))
    }

    @Test
    fun logMultibyteCharacterSplitAcrossNotificationsSurvives() {
        val bytes = "[log] ä\n".toByteArray(Charsets.UTF_8)
        val log = LogStream()
        log.push(bytes.copyOfRange(0, 7))
        assertEquals(listOf("[log] ä"), log.push(bytes.copyOfRange(7, bytes.size)))
    }

    @Test
    fun logTagAndDroppedMarker() {
        assertEquals("can", logTag("[can] x"))
        assertNull(logTag("no tag"))
        assertNull(logTag("[] x"))
        assertEquals(3, logDropped("[log] dropped 3"))
        assertNull(logDropped("[log] other"))
        assertEquals(listOf("status", "can", "can wake"), LogStream.QUICK_COMMANDS)
    }
}
