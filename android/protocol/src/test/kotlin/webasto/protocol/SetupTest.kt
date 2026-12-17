package webasto.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

// Setup encoders, validation, steps and the key derivations.
class SetupTest {
    private val code = "ABCDEFGHJK"
    // Python: hashlib.pbkdf2_hmac('sha256', b'ABCDEFGHJK', b'webasto-prov-v1', 4000, 32).hex()
    private val kpRef = "cfcbb69767685ba4426fa11678116b994e4202fb7deda1828ceb8288977a546b"
    // Python: hashlib.pbkdf2_hmac('sha256', b'ABCDE-FGHJK-LMNPQ-RSTUV-WXYZ2', b'webasto-lora-v1', 600000, 16).hex()
    private val loraRef = "a63f721171576e80ded3e1ab7761c3da"

    private val loraKey = ByteArray(16) { (it + 1).toByte() }

    private fun form(code: String = this.code, bleKey: ByteArray? = null, loraKey: ByteArray? = null) = SetupForm(code, bleKey, loraKey)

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
        assertEquals("3609" + hex(loraKey), hex(Setup.buildVictronSet(9, loraKey)))
        assertEquals("360a", hex(Setup.buildVictronSet(10, ByteArray(0))))
        assertEquals(listOf(1, 2), listOf(Setup.TYPE_LORA, Setup.TYPE_BLE))
    }

    @Test
    fun setLengthRulesAndCommandId() {
        assertFailsWith<IllegalArgumentException> { Setup.buildSet(1, Setup.TYPE_LORA, ByteArray(15)) }
        assertFailsWith<IllegalArgumentException> { Setup.buildSet(1, Setup.TYPE_LORA, ByteArray(17)) }
        assertFailsWith<IllegalArgumentException> { Setup.buildSet(1, Setup.TYPE_BLE, ByteArray(16)) }
        assertFailsWith<IllegalArgumentException> { Setup.buildSet(1, Setup.TYPE_BLE, ByteArray(33)) }
        for (gone in 3..5) assertFailsWith<IllegalArgumentException>("type $gone") { Setup.buildSet(1, gone, ByteArray(1)) }
        assertFailsWith<IllegalArgumentException> { Setup.buildSet(1, 0, ByteArray(1)) }
        assertFailsWith<IllegalArgumentException> { Setup.buildClear(0) }
        assertFailsWith<IllegalArgumentException> { Setup.buildCommit(256) }
        assertFailsWith<IllegalArgumentException> { Setup.buildVictronSet(1, ByteArray(15)) }
    }

    @Test
    fun payloadLimitOfOneCommandIs224Bytes() {
        assertEquals(224, Setup.encodeCommand(Proto.OP_PROV_SET, 1, ByteArray(222)).size)
        assertFailsWith<IllegalArgumentException> { Setup.encodeCommand(Proto.OP_PROV_SET, 1, ByteArray(223)) }
    }

    @Test
    fun validationOfTheWholeForm() {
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
    }

    @Test
    fun theStepsAreTheKeysTheFormCarries() {
        val k = ByteArray(32) { 7 }
        val both = Setup.buildSteps(form(loraKey = loraKey, bleKey = k))
        assertEquals(listOf(StepKind.LORA_KEY, StepKind.BLE_KEY), both.map { it.kind })
        assertEquals(listOf(1, 2), both.map { it.type })
        assertContentEquals(loraKey, both[0].payload)
        assertContentEquals(k, both[1].payload)
        assertEquals(listOf(StepKind.LORA_KEY), Setup.buildSteps(form(loraKey = loraKey)).map { it.kind })
        assertEquals(listOf(StepKind.BLE_KEY), Setup.buildSteps(form(bleKey = k)).map { it.kind })
        assertEquals(emptyList(), Setup.buildSteps(form()))
    }

    @Test
    fun setupFlowAsFramesSetThenCommitWithDistinctIds() {
        val ble = ByteArray(32) { 9 }
        val frames = Setup.setupFrames(Setup.buildSteps(form(loraKey = loraKey, bleKey = ble)), 254)
        assertEquals(listOf(0x30, 0x30, 0x32), frames.map { it[0].toInt() })
        assertEquals(listOf(254, 255, 1), frames.map { it[1].toInt() and 0xFF }, "ids wrap past 255 and skip 0")
        assertEquals(listOf(1, 2), frames.dropLast(1).map { it[2].toInt() })
        assertEquals(hex(loraKey), hex(frames[0].copyOfRange(3, frames[0].size)))
        assertEquals(hex(ble), hex(frames[1].copyOfRange(3, frames[1].size)))
        assertEquals(2, frames.last().size)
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
