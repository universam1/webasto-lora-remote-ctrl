package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import webasto.protocol.CmdResult
import webasto.protocol.CommandResult
import webasto.protocol.MqttInput
import webasto.protocol.Proto
import webasto.protocol.Role
import webasto.protocol.SetupForm
import webasto.protocol.SetupVerdict
import webasto.protocol.Stage
import webasto.protocol.WifiInput

// Mirrors pwa/test/setup.test.js for the flows: what is sent, in which order, and which message the user gets.
class SettingsFlowsTest {
    private class Link(private val verdicts: List<SetupVerdict> = emptyList(), val firstId: Int = 7) : FrameLink {
        val sent = mutableListOf<ByteArray>()
        private var n = 0
        override fun nextCmdId() = firstId
        override suspend fun setup(frames: List<ByteArray>): SetupOutcome {
            val out = mutableListOf<SetupVerdict>()
            for (f in frames) {
                sent.add(f)
                val v = verdicts.getOrElse(n++) { SetupVerdict.OK }
                out.add(v)
                if (v != SetupVerdict.OK) break
            }
            return SetupOutcome(out, frames.size)
        }
        val ops get() = sent.map { it[0].toInt() and 0xFF }
    }

    private val lora = ByteArray(16) { 2 }
    private val ble = ByteArray(32) { 1 }
    private val code = "abcd-efghjk"

    private fun form(
        keys: Boolean = true, wifi: List<WifiInput> = listOf(WifiInput("HomeNet", "user", "pw", "anon"), WifiInput("Home", "", "pw2"), WifiInput()),
        mqtt: MqttInput = MqttInput("broker.example", "1883", "mu", "mp"), code: String = this.code,
    ) = SetupForm(code, if (keys) ble else null, if (keys) lora else null, wifi, mqtt)

    private class Prov(val link: Link, val role: Int = Role.RECEIVER) {
        var closed = false
        var code: String? = null
        val connect: suspend (String) -> ProvOutcome = { c -> code = c; ProvOutcome.Connected(link, role) { closed = true } }
    }

    private fun texts(r: FlowResult) = r.text.map { it.msg }

    // ---------- runSetup ----------

    @Test
    fun setupSendsTheFilledPartsOneByOneThenCommit() = runBlocking {
        val p = Prov(Link())
        val progress = mutableListOf<Say>()
        val r = runSetup(form(), p.connect) { progress.add(it) }
        assertTrue(r.ok)
        assertEquals("ABCDEFGHJK", p.code)
        // LoRa key, WLAN 1, WLAN 2, MQTT, BLE key, commit
        assertEquals(listOf(0x30, 0x30, 0x30, 0x30, 0x30, 0x32), p.link.ops)
        assertEquals(listOf(7, 8, 9, 10, 11, 12), p.link.sent.map { it[1].toInt() })
        assertTrue(p.closed)
        assertEquals(listOf(Msg.SETUP_DONE), texts(r))
        assertEquals(Msg.CONNECTING, progress.first().msg)
        assertEquals(Say(Msg.SENDING_STEP, listOf(Say(Msg.LABEL_LORA), 1, 5)), progress[1])
        assertEquals(Say(Msg.SENDING_STEP, listOf(Say(Msg.LABEL_WIFI, listOf(2)), 3, 5)), progress[3])
        assertEquals(Msg.APPLYING, progress.last().msg)
        assertEquals(Role.RECEIVER, r.role)
    }

    @Test
    fun senderGetsWifiAndKeysButNoMqtt() = runBlocking {
        val p = Prov(Link(), Role.SENDER)
        val r = runSetup(form(), p.connect)
        assertTrue(r.ok)
        assertEquals(listOf(0x30, 0x30, 0x30, 0x30, 0x32), p.link.ops)
        assertEquals(listOf(Msg.SETUP_DONE, Msg.MQTT_SKIPPED), texts(r))
        assertEquals(Role.SENDER, r.role)
    }

    @Test
    fun noKeysIsSaidInTheResult() = runBlocking {
        val p = Prov(Link())
        val r = runSetup(form(keys = false), p.connect)
        assertTrue(r.ok)
        assertEquals(listOf(Msg.SETUP_DONE, Msg.NO_KEYS_SENT), texts(r))
    }

    @Test
    fun invalidInputNeverConnects() = runBlocking {
        val never: suspend (String) -> ProvOutcome = { error("connected") }
        val noCode = runSetup(form(code = ""), never)
        assertTrue(noCode.invalid)
        assertEquals("code", noCode.invalidField)
        assertEquals(listOf(Msg.CODE_MISSING), texts(noCode))

        val short = runSetup(form(code = "ABC"), never)
        assertEquals(Say(Msg.CODE_LENGTH, listOf(3, 10)), short.text[0])

        val chars = runSetup(form(code = "ABCDEFGHIO"), never)
        assertEquals(Say(Msg.CODE_CHARS, listOf("IO")), chars.text[0])

        val ssid = runSetup(form(wifi = listOf(WifiInput("", "", "pw"), WifiInput(), WifiInput())), never)
        assertEquals("ssid0", ssid.invalidField)
        assertEquals(Say(Msg.SSID_MISSING, listOf(1)), ssid.text[0])

        val port = runSetup(form(mqtt = MqttInput("b", "70000")), never)
        assertEquals("port", port.invalidField)

        val nothing = runSetup(form(keys = false, wifi = List(3) { WifiInput() }, mqtt = MqttInput(port = "1883")), never)
        assertEquals("none", nothing.invalidField)
        assertEquals(listOf(Msg.NOTHING_ENTERED), texts(nothing))
    }

    @Test
    fun tooLongNamesPlaceAndLimit() = runBlocking {
        val never: suspend (String) -> ProvOutcome = { error("connected") }
        val r = runSetup(form(wifi = listOf(WifiInput(), WifiInput("x".repeat(33), "", "pw"), WifiInput())), never)
        assertEquals("ssid1", r.invalidField)
        assertEquals(Say(Msg.TOO_LONG, listOf(Say(Msg.LABEL_WIFI, listOf(2)), Say(Msg.LIMIT_SSID), 32)), r.text[0])
        val m = runSetup(form(mqtt = MqttInput("b".repeat(65), "1883")), never)
        assertEquals(Say(Msg.TOO_LONG, listOf(Say(Msg.LABEL_MQTT), Say(Msg.LIMIT_BROKER), 64)), m.text[0])
    }

    @Test
    fun namesLoseBlanksAtTheEdgesPasswordsKeepThem() = runBlocking {
        val p = Prov(Link())
        runSetup(form(wifi = listOf(WifiInput("  Home ", "", " pw "), WifiInput(), WifiInput()), mqtt = MqttInput(), keys = false), p.connect)
        val frame = p.link.sent[0]
        // [op][id][type 3][slot 0][len 4 "Home"][len 0][len 4 " pw "][len 0]
        assertContentEquals(byteArrayOf(0x30, 7, 3, 0, 4) + "Home".toByteArray() + byteArrayOf(0, 4) + " pw ".toByteArray() + byteArrayOf(0), frame)
    }

    @Test
    fun aFailedSetStopsTheRunWithoutCommit() = runBlocking {
        val p = Prov(Link(listOf(SetupVerdict.OK, SetupVerdict.FAILED)))
        val r = runSetup(form(), p.connect)
        assertFalse(r.ok)
        assertEquals(2, p.link.sent.size)
        assertTrue(p.closed)
        assertEquals(Say(Msg.STEP_FAILED, listOf(Say(Msg.LABEL_WIFI, listOf(1)), Say(Msg.REASON_FAILED))), r.text[0])
    }

    @Test
    fun commitWithoutAnswerIsUnconfirmedWithOkItIsSuccess() = runBlocking {
        val n = Prov(Link(List(5) { SetupVerdict.OK } + SetupVerdict.NO_ANSWER))
        val r = runSetup(form(), n.connect)
        assertFalse(r.ok)
        assertTrue(r.unconfirmed)
        assertEquals(listOf(Msg.UNCONFIRMED_SETUP), texts(r))
        assertTrue(n.closed)

        val busy = Prov(Link(List(5) { SetupVerdict.OK } + SetupVerdict.BUSY))
        val b = runSetup(form(), busy.connect)
        assertFalse(b.ok)
        assertFalse(b.unconfirmed)
        assertEquals(Say(Msg.APPLY_FAILED, listOf(Say(Msg.RESULT_BUSY))), b.text[0])
    }

    @Test
    fun connectFailureIsPassedOn() = runBlocking {
        val wrong = runSetup(form(), connect = { ProvOutcome.Failed(say(Msg.CODE_WRONG)) })
        assertFalse(wrong.ok)
        assertEquals(listOf(Msg.CODE_WRONG), texts(wrong))
        val cancelled = runSetup(form(), connect = { ProvOutcome.Failed(say(Msg.CONNECT_FAILED, "x"), cancelled = true) })
        assertTrue(cancelled.cancelled)
    }

    // ---------- runClear ----------

    @Test
    fun clearSendsClearThenCommit() = runBlocking {
        val p = Prov(Link())
        val r = runClear(code, p.connect)
        assertTrue(r.ok)
        assertEquals(listOf(0x31, 0x32), p.link.ops)
        assertTrue(p.closed)
        assertEquals(listOf(Msg.CLEAR_DONE), texts(r))
    }

    @Test
    fun clearNeedsAValidCodeAndStopsAfterAFailure() = runBlocking {
        val bad = runClear("", { error("connected") })
        assertTrue(bad.invalid)
        assertEquals("code", bad.invalidField)
        val p = Prov(Link(listOf(SetupVerdict.UNSUPPORTED)))
        val r = runClear(code, p.connect)
        assertFalse(r.ok)
        assertEquals(1, p.link.sent.size)
        assertEquals(Say(Msg.STEP_FAILED, listOf(Say(Msg.LABEL_CLEAR), Say(Msg.RESULT_UNSUPPORTED))), r.text[0])
    }

    // ---------- runNetChange ----------

    @Test
    fun netChangeOnTheReceiverSendsNetSetThenNetCommit() = runBlocking {
        val l = Link()
        val r = runNetChange(form(keys = false), Role.RECEIVER, l)
        assertTrue(r.ok)
        assertEquals(listOf(0x34, 0x34, 0x34, 0x35), l.ops)
        // the keys never go through this path, whatever the form holds
        val keyed = Link()
        runNetChange(form(), Role.RECEIVER, keyed)
        assertEquals(listOf(0x34, 0x34, 0x34, 0x35), keyed.ops)
        assertEquals(listOf(Msg.NET_DONE), texts(r))
    }

    @Test
    fun netChangeOnTheSenderSkipsMqtt() = runBlocking {
        val l = Link()
        val r = runNetChange(form(), Role.SENDER, l)
        assertTrue(r.ok)
        assertEquals(listOf(0x34, 0x34, 0x35), l.ops)
        assertEquals(listOf(Msg.NET_DONE, Msg.MQTT_SKIPPED), texts(r))

        val only = Link()
        val none = runNetChange(form(wifi = List(3) { WifiInput() }), Role.SENDER, only)
        assertFalse(none.ok)
        assertTrue(only.sent.isEmpty())
        assertEquals(listOf(Msg.NOTHING_TO_SEND), texts(none))
    }

    @Test
    fun netChangeNothingFilledIsInvalid() = runBlocking {
        val l = Link()
        val r = runNetChange(form(keys = true, wifi = List(3) { WifiInput() }, mqtt = MqttInput(port = "1883")), Role.RECEIVER, l)
        assertTrue(r.invalid)
        assertEquals("none", r.invalidField)
        assertTrue(l.sent.isEmpty())
    }

    @Test
    fun netChangeBusyHasItsOwnTextAndStopsWithoutCommit() = runBlocking {
        val l = Link(listOf(SetupVerdict.OK, SetupVerdict.BUSY))
        val r = runNetChange(form(), Role.RECEIVER, l)
        assertFalse(r.ok)
        assertTrue(r.busy)
        assertEquals(listOf(0x34, 0x34), l.ops)
        assertEquals(listOf(Msg.DEVICE_BUSY), texts(r))

        val c = Link(List(3) { SetupVerdict.OK } + SetupVerdict.BUSY)
        val rc = runNetChange(form(), Role.RECEIVER, c)
        assertTrue(rc.busy)
        assertEquals(listOf(Msg.DEVICE_BUSY), texts(rc))
    }

    @Test
    fun netChangeCommitWithoutAnswerIsUnconfirmed() = runBlocking {
        val l = Link(List(3) { SetupVerdict.OK } + SetupVerdict.NO_ANSWER)
        val r = runNetChange(form(), Role.RECEIVER, l)
        assertFalse(r.ok)
        assertTrue(r.unconfirmed)
        assertEquals(listOf(Msg.UNCONFIRMED_NET), texts(r))
    }

    // ---------- Victron ----------

    @Test
    fun victronKeyGoesOutWithExactly16Bytes() = runBlocking {
        val l = Link()
        val r = runVictron("0x" + "0123456789ABCDEF".repeat(2), false, l)
        assertTrue(r.ok)
        assertEquals(listOf(Msg.VICTRON_SENT), texts(r))
        val f = l.sent.single()
        assertEquals(2 + 16, f.size)
        assertEquals(Proto.OP_VICTRON_SET, f[0].toInt())
        assertEquals(0x01, f[2].toInt())
        assertEquals(0xEF, f[17].toInt() and 0xFF)
    }

    @Test
    fun victronClearSendsEmptyArgsAndAnEmptyFieldDoesNotClear() = runBlocking {
        val l = Link()
        val r = runVictron("ignored", true, l)
        assertTrue(r.ok)
        assertEquals(listOf(Msg.VICTRON_CLEARED), texts(r))
        assertEquals(2, l.sent.single().size)

        val e = Link()
        val empty = runVictron("  ", false, e)
        assertTrue(empty.invalid)
        assertTrue(e.sent.isEmpty())
        assertEquals(listOf(Msg.VICTRON_MISSING), texts(empty))
    }

    @Test
    fun victronInvalidInputIsRejectedBeforeAnythingIsSent() = runBlocking {
        val l = Link()
        assertEquals(listOf(Msg.VICTRON_HEX), texts(runVictron("xyz", false, l)))
        assertEquals(listOf(Msg.VICTRON_HEX), texts(runVictron("00".repeat(15), false, l)))
        assertEquals(listOf(Msg.VICTRON_ZERO), texts(runVictron("0".repeat(32), false, l)))
        assertTrue(l.sent.isEmpty())
    }

    @Test
    fun victronAnswersHaveTheirOwnTexts() = runBlocking {
        val key = "11".repeat(16)
        val busy = runVictron(key, false, Link(listOf(SetupVerdict.BUSY)))
        assertTrue(busy.busy)
        assertEquals(listOf(Msg.DEVICE_BUSY), texts(busy))
        assertEquals(listOf(Msg.VICTRON_REJECTED), texts(runVictron(key, false, Link(listOf(SetupVerdict.UNSUPPORTED)))))
        assertEquals(listOf(Msg.VICTRON_NOT_STORED), texts(runVictron(key, false, Link(listOf(SetupVerdict.NOT_ADOPTED)))))
        val drop = runVictron(key, false, Link(listOf(SetupVerdict.NO_ANSWER)))
        assertFalse(drop.ok)
        assertEquals(Say(Msg.STEP_FAILED, listOf(Say(Msg.LABEL_VICTRON), Say(Msg.REASON_NO_ANSWER))), drop.text[0])
    }

    // ---------- firmware update ----------

    private fun res(stage: Int, result: Int = 0) = CommandResult(1, stage, result, 0)

    @Test
    fun updateIsRefusedLocallyWithoutAConnection() = runBlocking {
        val r = runUpdate(false, { error("sent") })
        assertFalse(r.ok)
        assertEquals(listOf(Msg.NOT_CONNECTED), texts(r))
    }

    @Test
    fun updateShowsTheStagesAndTheInstallResult() = runBlocking {
        val shown = mutableListOf<Msg>()
        val done = res(Stage.DONE, CmdResult.OK)
        val r = runUpdate(true, { onStage -> onStage(res(Stage.QUEUED)); onStage(done); CommandOutcome(true, done, null) }) { shown.add(it.msg) }
        assertTrue(r.ok)
        assertEquals(listOf(Msg.FW_SENDING, Msg.FW_RUNNING, Msg.FW_INSTALLED), shown)
        assertEquals(listOf(Msg.FW_INSTALLED), texts(r))
    }

    @Test
    fun updateShowsOnlyTheStageTextBeforeTheFinalResult() {
        assertEquals(Say(Msg.STAGE_SENT), updateSay(res(Stage.SENT)))
        assertEquals(Say(Msg.STAGE_ACKED), updateSay(res(Stage.ACKED)))
        assertEquals(Say(Msg.FW_RUNNING), updateSay(res(Stage.QUEUED)))
    }

    @Test
    fun everyUpdateFailureCodeHasItsOwnText() = runBlocking {
        suspend fun fail(code: Int): Msg {
            val f = res(Stage.FAILED, code)
            return runUpdate(true, { CommandOutcome(false, f, CommandFailure.DEVICE) }).text.single().msg
        }
        assertEquals(Msg.FW_UP_TO_DATE, fail(CmdResult.NOT_ADOPTED))
        assertEquals(Msg.FW_NO_NETWORK, fail(CmdResult.UNSUPPORTED))
        assertEquals(Msg.FW_BUSY, fail(CmdResult.BUSY))
        assertEquals(Msg.FW_TIMEOUT, fail(CmdResult.TIMEOUT))
        assertEquals(Msg.FW_FAILED, fail(CmdResult.LOW_MEMORY))
        assertEquals(Msg.FW_OTHER, fail(CmdResult.NO_BUS))
        // DONE with another code than Ok is not the install text
        val odd = res(Stage.DONE, CmdResult.OK_UNCONFIRMED)
        val r = runUpdate(true, { CommandOutcome(true, odd, null) })
        assertFalse(r.ok)
        assertEquals(Say(Msg.FW_OTHER, listOf(Say(Msg.STAGE_DONE), Say(Msg.RESULT_OK_UNCONFIRMED))), r.text.single())
    }

    @Test
    fun updateWithoutAResultShowsTheFailureOfTheCommand() = runBlocking {
        val r = runUpdate(true, { CommandOutcome.failed(CommandFailure.TIMEOUT) })
        assertFalse(r.ok)
        assertEquals(listOf(Msg.TIMEOUT), texts(r))
        val busy = runUpdate(true, { CommandOutcome.failed(CommandFailure.BUSY) })
        assertEquals(listOf(Msg.CMD_RUNNING), texts(busy))
    }

    // ---------- console, TX power, small helpers ----------

    @Test
    fun consoleAcceptsOnlyWhatTheFirmwareAccepts() {
        assertEquals("status", consoleCommand("status"))
        assertEquals("can wake", consoleCommand("  CAN   Wake "))
        assertEquals("txpower 12", consoleCommand("txpower 12"))
        assertNull(consoleCommand("sleep"))
        assertNull(consoleCommand("status; reboot"))
        assertNull(consoleCommand("txpower"))
        assertNull(consoleCommand(""))
    }

    @Test
    fun highTxPowerNeedsConfirmationAutoDoesNot() {
        assertEquals(TxStep.SEND, txStep(0))
        assertEquals(TxStep.SEND, txStep(2))
        assertEquals(TxStep.SEND, txStep(10))
        assertEquals(TxStep.CONFIRM, txStep(11))
        assertEquals(TxStep.CONFIRM, txStep(20))
    }

    @Test
    fun commandTextsShowTheResultFromTheFinalStageOn() {
        assertEquals(listOf(Say(Msg.STAGE_ACKED)), commandSay(res(Stage.ACKED, 0)))
        assertEquals(listOf(Say(Msg.STAGE_FAILED), Say(Msg.RESULT_BUSY)), commandSay(res(Stage.FAILED, CmdResult.BUSY)))
        assertEquals(Say(Msg.RESULT_UNKNOWN, listOf(42)), resultSay(42))
        assertEquals(Say(Msg.STAGE_UNKNOWN, listOf(9)), stageSay(9))
    }

    @Test
    fun deviceNameFollowsTheRoleAndTheAddress() {
        assertEquals("Webasto-RX-12AB", bleName(Role.RECEIVER, "AA:BB:CC:DD:12:ab"))
        assertEquals("Webasto-TX-12AB", bleName(Role.SENDER, "AA:BB:CC:DD:12:AB"))
        assertEquals("", bleName(Role.RECEIVER, null))
    }
}
