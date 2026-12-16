package webasto.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

// Mirrors pwa/test/setup.test.js (encoders, validation, steps) and the key derivations of blecrypto.
class SetupTest {
    private val code = "ABCDEFGHJK"
    // Python: hashlib.pbkdf2_hmac('sha256', b'ABCDEFGHJK', b'webasto-prov-v1', 4000, 32).hex()
    private val kpRef = "cfcbb69767685ba4426fa11678116b994e4202fb7deda1828ceb8288977a546b"
    // Python: hashlib.pbkdf2_hmac('sha256', b'ABCDE-FGHJK-LMNPQ-RSTUV-WXYZ2', b'webasto-lora-v1', 600000, 16).hex()
    private val loraRef = "a63f721171576e80ded3e1ab7761c3da"

    private fun str(s: String): ByteArray = byteArrayOf(s.toByteArray().size.toByte()) + s.toByteArray()
    private fun ints(vararg a: Int) = ByteArray(a.size) { a[it].toByte() }
    private val loraKey = ByteArray(16) { (it + 1).toByte() }

    private fun form(
        code: String = this.code, bleKey: ByteArray? = null, loraKey: ByteArray? = null,
        wifi: List<WifiInput> = List(3) { WifiInput() }, mqtt: MqttInput = MqttInput(),
    ) = SetupForm(code, bleKey, loraKey, wifi, mqtt)

    private fun fields(f: SetupForm) = Setup.validate(f).map { it.field }

    @Test
    fun provisioningKeyMatchesTheHashlibReference() {
        assertEquals(kpRef, hex(deriveProvKey(code)))
        assertEquals(4000, Proto.PROV_ITER)
        assertEquals("webasto-prov-v1", Proto.PROV_SALT)
        assertNotEquals(kpRef, hex(deriveProvKey("ABCDEFGHJL")))
    }

    @Test
    fun loraKeyComesFromThePassphraseWithItsOwnSalt() {
        val pass = "ABCDE-FGHJK-LMNPQ-RSTUV-WXYZ2"
        val lora = deriveLoraKey(pass)
        assertEquals(16, lora.size)
        assertEquals(loraRef, hex(lora))
        assertNotEquals(hex(lora), hex(deriveKey(pass).copyOf(16)), "independent of the BLE key")
        assertEquals(hex(lora), hex(deriveLoraKey(pass)), "deterministic")
        assertNotEquals(hex(lora), hex(deriveLoraKey(pass + "x")))
    }

    @Test
    fun randomPassphraseIs24CharactersOfTheCodeAlphabet() {
        val a = randomPassphrase()
        val b = randomPassphrase()
        assertTrue(Regex("^[A-HJ-NP-Z2-9]{24}$").matches(a), a.length.toString())
        assertTrue(a.length >= Proto.MIN_PASSPHRASE)
        assertNotEquals(a, b)
    }

    @Test
    fun codeNormalisationAndValidation() {
        assertEquals(code, Setup.normalizeCode(" abcd efgh\tjk\n"))
        assertTrue(Setup.validCode("abcdefghjk"))
        assertTrue(Setup.validCode("A B C D E 2 3 4 5 6"))
        assertFalse(Setup.validCode("ABCDEFGHJ"), "9 characters")
        assertFalse(Setup.validCode("ABCDEFGHJKL"), "11 characters")
        for (bad in listOf("0", "1", "I", "O")) assertFalse(Setup.validCode("ABCDEFGHJ$bad"), bad)
        assertFalse(Setup.validCode(""))
        assertFalse(Setup.validCode(null))
        assertEquals(10, Setup.CODE_LEN)
    }

    @Test
    fun commandBuildersForSetClearAndCommit() {
        assertEquals("3107", hex(Setup.buildClear(7)))
        assertEquals("3208", hex(Setup.buildCommit(8)))
        assertEquals("300301" + hex(loraKey), hex(Setup.buildSet(3, Setup.TYPE_LORA, loraKey)))
        val ble = ByteArray(32) { (0xff - it).toByte() }
        assertEquals("300402" + hex(ble), hex(Setup.buildSet(4, Setup.TYPE_BLE, ble)))
        assertEquals("3405" + "03" + "00", hex(Setup.buildNetSet(5, Setup.TYPE_WIFI, byteArrayOf(0))))
        assertEquals("3506", hex(Setup.buildNetCommit(6)))
        assertEquals("3609" + hex(loraKey), hex(Setup.buildVictronSet(9, loraKey)))
        assertEquals("360a", hex(Setup.buildVictronSet(10, ByteArray(0))))
        assertEquals(listOf(1, 2, 3, 4), listOf(Setup.TYPE_LORA, Setup.TYPE_BLE, Setup.TYPE_WIFI, Setup.TYPE_MQTT))
    }

    @Test
    fun setLengthRulesAndCommandId() {
        assertFailsWith<IllegalArgumentException> { Setup.buildSet(1, Setup.TYPE_LORA, ByteArray(15)) }
        assertFailsWith<IllegalArgumentException> { Setup.buildSet(1, Setup.TYPE_LORA, ByteArray(17)) }
        assertFailsWith<IllegalArgumentException> { Setup.buildSet(1, Setup.TYPE_BLE, ByteArray(16)) }
        assertFailsWith<IllegalArgumentException> { Setup.buildSet(1, Setup.TYPE_BLE, ByteArray(33)) }
        assertFailsWith<IllegalArgumentException> { Setup.buildSet(1, 5, ByteArray(1)) }
        assertFailsWith<IllegalArgumentException> { Setup.buildSet(1, 0, ByteArray(1)) }
        assertFailsWith<IllegalArgumentException> { Setup.buildClear(0) }
        assertFailsWith<IllegalArgumentException> { Setup.buildCommit(256) }
        assertFailsWith<IllegalArgumentException> { Setup.buildVictronSet(1, ByteArray(15)) }
    }

    @Test
    fun payloadLimitOfOneCommandIs224Bytes() {
        assertEquals(224, Setup.encodeCommand(Proto.OP_PROV_SET, 1, ByteArray(222)).size)
        assertFailsWith<IllegalArgumentException> { Setup.encodeCommand(Proto.OP_PROV_SET, 1, ByteArray(223)) }
        val w = WifiInput("a".repeat(32), "b".repeat(64), "c".repeat(64), "d".repeat(32))
        val p = Setup.encodeWifiSlot(0, w)
        assertEquals(1 + 33 + 65 + 65 + 33, p.size)
        assertEquals(2 + 1 + p.size, Setup.buildSet(1, Setup.TYPE_WIFI, p).size)
        assertTrue(Setup.buildSet(1, Setup.TYPE_WIFI, p).size <= Setup.MAX_CMD)
        val m = Setup.encodeMqtt(MqttInput("x".repeat(64), "8883", "u".repeat(64), "p".repeat(64)))
        assertTrue(Setup.buildSet(1, Setup.TYPE_MQTT, m).size <= Setup.MAX_CMD)
    }

    @Test
    fun wifiSlotEncodingExactBytes() {
        assertContentEquals(ints(0) + str("Corp") + str("bob") + str("pw") + str("anon"),
            Setup.encodeWifiSlot(0, WifiInput("Corp", "bob", "pw", "anon")))
        // slots 1 and 2 are PSK: user and anonymousId are forced empty
        assertContentEquals(ints(1) + str("Home") + ints(0) + str("secret12") + ints(0),
            Setup.encodeWifiSlot(1, WifiInput("Home", "ignored", "secret12", "ignored")))
        assertContentEquals(ints(2) + str("Van") + ints(0, 0, 0), Setup.encodeWifiSlot(2, WifiInput("Van")))
        assertContentEquals(ints(1, 0, 0, 0, 0), Setup.encodeWifiSlot(1, WifiInput()), "empty ssid disables a slot")
        assertFailsWith<IllegalArgumentException> { Setup.encodeWifiSlot(3, WifiInput("x")) }
        assertFailsWith<IllegalArgumentException> { Setup.encodeWifiSlot(-1, WifiInput("x")) }
    }

    @Test
    fun stringsCountUtf8BytesNotCharacters() {
        assertEquals(2, Setup.utf8Len("ä"))
        assertEquals(3, Setup.utf8Len("€"))
        assertContentEquals(ints(4, 0x42, 0xc3, 0xa4, 0x72), Setup.encodeString("Bär", 32))
        Setup.encodeString("ä".repeat(16), 32)
        assertFailsWith<IllegalArgumentException> { Setup.encodeString("ä".repeat(17), 32) }
        assertFailsWith<IllegalArgumentException> { Setup.encodeWifiSlot(1, WifiInput("ä".repeat(17))) }
        assertFailsWith<IllegalArgumentException> { Setup.encodeWifiSlot(1, WifiInput("x", password = "a".repeat(65))) }
        assertFailsWith<IllegalArgumentException> { Setup.encodeWifiSlot(0, WifiInput("x", user = "a".repeat(65))) }
        assertFailsWith<IllegalArgumentException> { Setup.encodeWifiSlot(0, WifiInput("x", anonymousId = "a".repeat(33))) }
    }

    @Test
    fun mqttEncodingExactBytes() {
        assertContentEquals(ints(0x5b, 0x07) + str("mq.local") + str("ha") + str("pw"), Setup.encodeMqtt(MqttInput("mq.local", "1883", "ha", "pw")))
        assertContentEquals(ints(0xb3, 0x22) + str("b") + ints(0, 0), Setup.encodeMqtt(MqttInput("b", "8883")))
        assertContentEquals(ints(0xff, 0xff, 1, 0x62, 0, 0), Setup.encodeMqtt(MqttInput("b", "65535")))
        assertContentEquals(ints(1, 0, 1, 0x62, 0, 0), Setup.encodeMqtt(MqttInput("b", "1")))
        for (port in listOf("0", "-1", "65536", "1.5", "x", "", "123456")) {
            assertFailsWith<IllegalArgumentException>(port) { Setup.encodeMqtt(MqttInput("b", port)) }
        }
        assertFailsWith<IllegalArgumentException> { Setup.encodeMqtt(MqttInput("", "1883")) }
        assertFailsWith<IllegalArgumentException> { Setup.encodeMqtt(MqttInput("x".repeat(65), "1883")) }
        assertFailsWith<IllegalArgumentException> { Setup.encodeMqtt(MqttInput("b", "1883", user = "u".repeat(65))) }
        assertFailsWith<IllegalArgumentException> { Setup.encodeMqtt(MqttInput("b", "1883", password = "p".repeat(65))) }
    }

    @Test
    fun validationOfTheWholeForm() {
        fun w(i: Int, x: WifiInput) = List(3) { if (it == i) x else WifiInput() }
        assertEquals(listOf("none"), fields(form()))
        assertEquals(listOf("code"), fields(form(code = "ABC", loraKey = loraKey)))
        assertEquals(emptyList(), fields(form(loraKey = loraKey)))
        assertEquals(emptyList(), fields(form(bleKey = ByteArray(32) { 1 })), "a stored key alone is something to send")
        assertEquals(listOf("code"), fields(form(code = "", loraKey = loraKey)), "everything else can be valid without the code")
        assertEquals(listOf("none", "code"), fields(form(code = "")), "the code is reported last")
        val c3 = Setup.codeErrors("abc").single()
        assertEquals(SetupErrorKind.CODE_LENGTH, c3.kind); assertEquals(listOf("3", "10"), c3.args.toList())
        val c1 = Setup.codeErrors("ABCDEFGHJ1").single()
        assertEquals(SetupErrorKind.CODE_CHARS, c1.kind); assertEquals("1", c1.args[0])
        assertEquals(SetupErrorKind.CODE_MISSING, Setup.codeErrors("").single().kind)
        assertEquals(emptyList(), Setup.codeErrors("abcde-fghjk"), "case and a dash do not matter")
        // WiFi
        assertEquals(listOf("ssid1"), fields(form(wifi = w(1, WifiInput(password = "x")))))
        assertEquals(emptyList(), fields(form(wifi = w(0, WifiInput("Corp", "u", "p")))))
        assertEquals(emptyList(), fields(form(wifi = w(0, WifiInput("Corp", password = "p")))), "the device accepts an empty user")
        assertEquals(listOf("ssid1"), fields(form(wifi = w(1, WifiInput("ä".repeat(17))))))
        assertEquals(listOf("pass2"), fields(form(wifi = w(2, WifiInput("x", password = "ä".repeat(33))))))
        assertEquals(listOf("user0"), fields(form(wifi = w(0, WifiInput("c", user = "ä".repeat(33))))))
        assertEquals(listOf("anon0"), fields(form(wifi = w(0, WifiInput("c", "u", anonymousId = "ä".repeat(17))))))
        // MQTT
        assertEquals(emptyList(), fields(form(mqtt = MqttInput("b", "1883"))))
        assertEquals(listOf("port"), fields(form(mqtt = MqttInput("b", "0"))))
        assertEquals(listOf("port"), fields(form(mqtt = MqttInput("b", "70000"))))
        assertEquals(listOf("broker"), fields(form(mqtt = MqttInput(user = "u"))))
        assertEquals(listOf("broker"), fields(form(mqtt = MqttInput("x".repeat(65), "1"))))
        assertEquals(listOf("mpass"), fields(form(mqtt = MqttInput("b", "1", password = "ä".repeat(33)))))
        val tooLong = Setup.validate(form(wifi = w(1, WifiInput("ä".repeat(17))))).single()
        assertEquals(SetupErrorKind.TOO_LONG, tooLong.kind)
        assertEquals(listOf("WLAN 2", "SSID", "32"), tooLong.args.toList())
    }

    @Test
    fun validateNetNeedsNoCodeAndKeysDoNotCount() {
        fun nf(f: SetupForm) = Setup.validateNet(f).map { it.field }
        assertEquals(listOf("none"), nf(form(code = "")))
        assertEquals(listOf("none"), nf(form(code = "", loraKey = loraKey, bleKey = ByteArray(32) { 1 })), "keys are not sent by this path")
        assertEquals(emptyList(), nf(form(code = "", wifi = listOf(WifiInput(), WifiInput("Home", password = "secret12"), WifiInput()))))
        assertEquals(emptyList(), nf(form(code = "", mqtt = MqttInput("b", "1883"))))
        assertEquals(listOf("port"), nf(form(code = "", mqtt = MqttInput("b", "0"))))
        assertEquals(listOf("ssid1"), nf(form(code = "", wifi = listOf(WifiInput(), WifiInput(password = "x"), WifiInput()))))
        assertEquals(listOf("none", "code"), fields(form(code = "")), "validate() of the setup is unchanged")
    }

    @Test
    fun namesLoseBlanksAtTheEdgesPasswordsKeepThem() {
        val f = Setup.cleanForm(form(
            wifi = listOf(WifiInput(" Corp ", " slang ", " p w ", " anon "), WifiInput("Home ", password = "secret12 "), WifiInput()),
            mqtt = MqttInput(" mq.example ", " 1883 ", "mobibluectrl ", " pw "),
        ))
        assertEquals(listOf("Corp", "slang", "anon", " p w "), listOf(f.wifi[0].ssid, f.wifi[0].user, f.wifi[0].anonymousId, f.wifi[0].password))
        assertEquals(listOf("Home", "secret12 "), listOf(f.wifi[1].ssid, f.wifi[1].password))
        assertEquals(listOf("mq.example", "1883", "mobibluectrl", " pw "), listOf(f.mqtt.broker, f.mqtt.port, f.mqtt.user, f.mqtt.password))
    }

    @Test
    fun stepsPerRole() {
        val f = form(
            loraKey = loraKey,
            wifi = listOf(WifiInput("Corp", "u", "p", "a"), WifiInput(), WifiInput("Van", password = "pppppppp")),
            mqtt = MqttInput("b", "1883"),
        )
        val k = ByteArray(32) { 7 }
        val rx = Setup.buildSteps(f, Role.RECEIVER, k)
        assertEquals(listOf(1, 3, 3, 4, 2), rx.steps.map { it.type })
        assertFalse(rx.skippedMqtt)
        assertEquals(listOf(0, 2), rx.steps.filter { it.kind == StepKind.WIFI }.map { it.payload[0].toInt() })
        assertEquals(listOf(StepKind.LORA_KEY, StepKind.WIFI, StepKind.WIFI, StepKind.MQTT, StepKind.BLE_KEY), rx.steps.map { it.kind })
        val tx = Setup.buildSteps(f, Role.SENDER, k)
        assertEquals(listOf(1, 3, 3, 2), tx.steps.map { it.type }, "the sender keeps the WLAN slots (firmware update), MQTT is skipped")
        assertTrue(tx.skippedMqtt)
        val txNoMqtt = Setup.buildSteps(form(wifi = listOf(WifiInput(), WifiInput("Home", password = "secret12"), WifiInput())), Role.SENDER, null)
        assertEquals(listOf(3), txNoMqtt.steps.map { it.type })
        assertFalse(txNoMqtt.skippedMqtt, "nothing was skipped without MQTT input")
        assertEquals(emptyList(), Setup.buildSteps(form(), Role.RECEIVER, null).steps)
    }

    @Test
    fun setupFlowAsFramesSetThenCommitWithDistinctIds() {
        val f = form(
            loraKey = loraKey, wifi = listOf(WifiInput(), WifiInput("Home", password = "secret12"), WifiInput()),
            mqtt = MqttInput("mq", "1883", "ha", "pw"),
        )
        val ble = ByteArray(32) { 9 }
        val frames = Setup.setupFrames(Setup.buildSteps(f, Role.RECEIVER, ble), 254)
        assertEquals(listOf(0x30, 0x30, 0x30, 0x30, 0x32), frames.map { it[0].toInt() })
        assertEquals(listOf(254, 255, 1, 2, 3), frames.map { it[1].toInt() and 0xFF }, "ids wrap past 255 and skip 0")
        assertEquals(listOf(1, 3, 4, 2), frames.dropLast(1).map { it[2].toInt() })
        assertEquals(hex(loraKey), hex(frames[0].copyOfRange(3, frames[0].size)))
        assertContentEquals(ints(1) + str("Home") + ints(0) + str("secret12") + ints(0), frames[1].copyOfRange(3, frames[1].size))
        assertContentEquals(ints(0x5b, 0x07) + str("mq") + str("ha") + str("pw"), frames[2].copyOfRange(3, frames[2].size))
        assertEquals(hex(ble), hex(frames[3].copyOfRange(3, frames[3].size)))
        assertEquals(2, frames.last().size)
    }

    @Test
    fun netChangeFramesUseNetOpsAndNeverSendKeys() {
        val f = form(
            loraKey = loraKey, bleKey = ByteArray(32) { 9 },
            wifi = listOf(WifiInput("Corp", "u", "p", "a"), WifiInput(), WifiInput("Van", password = "pppppppp")),
            mqtt = MqttInput("mq", "1883", "ha", "pw"),
        )
        val plan = Setup.buildSteps(SetupForm(wifi = f.wifi, mqtt = f.mqtt), Role.RECEIVER, null)
        val frames = Setup.netFrames(plan, 1)
        assertEquals(listOf(0x34, 0x34, 0x34, 0x35), frames.map { it[0].toInt() })
        assertEquals(listOf(3, 3, 4), frames.dropLast(1).map { it[2].toInt() })
        assertContentEquals(Setup.encodeWifiSlot(0, f.wifi[0]), frames[0].copyOfRange(3, frames[0].size))
        assertContentEquals(Setup.encodeMqtt(f.mqtt), frames[2].copyOfRange(3, frames[2].size))
        val onlyMqttSender = Setup.buildSteps(SetupForm(mqtt = f.mqtt), Role.SENDER, null)
        assertEquals(emptyList(), onlyMqttSender.steps, "only MQTT on the sender sends nothing")
        assertTrue(onlyMqttSender.skippedMqtt)
    }

    @Test
    fun clearSendsProvClearThenCommit() {
        val frames = Setup.clearFrames(7)
        assertEquals(listOf("3107", "3208"), frames.map { hex(it) })
    }

    @Test
    fun victronKeyParsing() {
        val vkey = "00112233445566778899aabbccddeeff"
        val bytes = unhex(vkey)
        val ok = Setup.parseVictronKey(" 0x" + vkey.uppercase().chunked(8).joinToString(" ") + "\n")
        assertContentEquals(bytes, assertIs<VictronKeyInput.Key>(ok).key)
        assertContentEquals(bytes, assertIs<VictronKeyInput.Key>(Setup.parseVictronKey(vkey)).key)
        assertIs<VictronKeyInput.Clear>(Setup.parseVictronKey("  "))
        assertIs<VictronKeyInput.Clear>(Setup.parseVictronKey(null))
        for (bad in listOf(vkey.substring(1), vkey + "0", vkey.substring(0, 31) + "g", vkey.substring(0, 31) + "é")) {
            assertEquals(SetupErrorKind.VICTRON_HEX, assertIs<VictronKeyInput.Invalid>(Setup.parseVictronKey(bad), bad).kind, bad)
        }
        for (zero in listOf("0".repeat(32), "0x" + "0".repeat(32))) {
            assertEquals(SetupErrorKind.VICTRON_ZERO, assertIs<VictronKeyInput.Invalid>(Setup.parseVictronKey(zero), zero).kind)
        }
        assertEquals("3609" + vkey, hex(Setup.buildVictronSet(9, bytes)))
        assertEquals(2 + 16, Setup.buildVictronSet(9, bytes).size)
    }

    @Test
    fun answersOfASetupCommand() {
        fun r(stage: Int, result: Int) = CommandResult(1, stage, result, 0)
        assertEquals(SetupVerdict.OK, Setup.verdict(r(Stage.DONE, CmdResult.OK)))
        assertEquals(SetupVerdict.PENDING, Setup.verdict(r(Stage.QUEUED, 0)))
        assertEquals(SetupVerdict.NO_ANSWER, Setup.verdict(null), "the link dropped without a result")
        assertEquals(SetupVerdict.BUSY, Setup.verdict(r(Stage.FAILED, CmdResult.BUSY)))
        assertEquals(SetupVerdict.UNSUPPORTED, Setup.verdict(r(Stage.FAILED, CmdResult.UNSUPPORTED)))
        assertEquals(SetupVerdict.NOT_ADOPTED, Setup.verdict(r(Stage.FAILED, CmdResult.NOT_ADOPTED)))
        assertEquals(SetupVerdict.FAILED, Setup.verdict(r(Stage.FAILED, CmdResult.TIMEOUT)))
        assertEquals(SetupVerdict.FAILED, Setup.verdict(r(Stage.DONE, CmdResult.OK_UNCONFIRMED)))
    }
}
