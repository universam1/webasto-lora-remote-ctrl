package webasto.protocol

// Device setup over BLE: payload encoders, validation and the setup flow as data.
// Secrets (keys, passwords) only pass through these functions; nothing is logged or stored here.

object Setup {
    const val TYPE_LORA = 1
    const val TYPE_BLE = 2

    const val ALPHABET = Proto.PASSPHRASE_ALPHABET
    const val CODE_LEN = 10
    const val MAX_CMD = 224 // plaintext of one command, op and cmdId included

    private val CODE_RE = Regex("^[$ALPHABET]{$CODE_LEN}$")
    private val SEPARATORS = Regex("[\\s\\p{Z}-]+")
    private val VICTRON_KEY_RE = Regex("^[0-9a-fA-F]{32}$")

    fun normalizeCode(s: String?): String = (s ?: "").replace(SEPARATORS, "").uppercase(java.util.Locale.ROOT)
    fun validCode(s: String?): Boolean = CODE_RE.matches(normalizeCode(s))

    // [op][cmdId][args], at most MAX_CMD bytes.
    fun encodeCommand(op: Int, cmdId: Int, args: ByteArray = ByteArray(0)): ByteArray {
        require(cmdId in 1..255) { "invalid command id $cmdId" }
        require(2 + args.size <= MAX_CMD) { "command longer than $MAX_CMD bytes" }
        return byteArrayOf(op.toByte(), cmdId.toByte()) + args
    }

    // Arguments of ProvSet: [type][payload]. LoRa key exactly 16 bytes, BLE key exactly 32.
    fun setArgs(type: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        require(!(type == TYPE_LORA && payload.size != Proto.LORA_KEY_LEN)) { "LoRa key: exactly 16 bytes" }
        require(!(type == TYPE_BLE && payload.size != Proto.KEY_LEN)) { "BLE key: exactly 32 bytes" }
        require(type in TYPE_LORA..TYPE_BLE) { "unknown type $type" }
        return byteArrayOf(type.toByte()) + payload
    }

    fun buildSet(cmdId: Int, type: Int, payload: ByteArray): ByteArray = encodeCommand(Proto.OP_PROV_SET, cmdId, setArgs(type, payload))
    fun buildClear(cmdId: Int): ByteArray = encodeCommand(Proto.OP_PROV_CLEAR, cmdId)
    fun buildCommit(cmdId: Int): ByteArray = encodeCommand(Proto.OP_PROV_COMMIT, cmdId)

    // Victron key (op 0x36): 16 bytes, or no args to clear.
    fun buildVictronSet(cmdId: Int, key: ByteArray): ByteArray {
        require(key.isEmpty() || key.size == Proto.VICTRON_KEY_LEN) { "Victron key: exactly 16 bytes" }
        return encodeCommand(Proto.OP_VICTRON_SET, cmdId, key)
    }

    // ---------- validation ----------

    fun codeErrors(code: String?): List<SetupError> {
        val c = normalizeCode(code)
        if (c.isEmpty()) return listOf(SetupError("code", SetupErrorKind.CODE_MISSING))
        val bad = c.filter { it !in ALPHABET }.toSet().joinToString("")
        if (bad.isNotEmpty()) return listOf(SetupError("code", SetupErrorKind.CODE_CHARS, bad))
        if (c.length != CODE_LEN) return listOf(SetupError("code", SetupErrorKind.CODE_LENGTH, c.length.toString(), CODE_LEN.toString()))
        return emptyList()
    }

    // The whole setup form. The code error comes last: the keys can be checked before the device window opens.
    fun validate(form: SetupForm): List<SetupError> {
        val errs = mutableListOf<SetupError>()
        if (form.loraKey == null && form.bleKey == null) errs.add(SetupError("none", SetupErrorKind.NOTHING))
        return errs + codeErrors(form.code)
    }

    // ---------- flow as data ----------

    // The steps for a validated form: LoRa key, then BLE key (the derived K), each only when the form carries it.
    fun buildSteps(f: SetupForm): List<SetupStep> {
        val steps = mutableListOf<SetupStep>()
        f.loraKey?.let { steps.add(SetupStep(StepKind.LORA_KEY, TYPE_LORA, it)) }
        f.bleKey?.let { steps.add(SetupStep(StepKind.BLE_KEY, TYPE_BLE, it)) }
        return steps
    }

    // Frames of a setup on a provisioning connection: ProvSet per step, then ProvCommit.
    // Command ids count up from firstCmdId with the usual wrap (never 0).
    fun setupFrames(steps: List<SetupStep>, firstCmdId: Int): List<ByteArray> =
        numbered(firstCmdId, steps.map { st -> { id: Int -> encodeCommand(Proto.OP_PROV_SET, id, setArgs(st.type, st.payload)) } } +
            { id: Int -> buildCommit(id) })

    // Frames of "delete everything": ProvClear, then ProvCommit.
    fun clearFrames(firstCmdId: Int): List<ByteArray> = numbered(firstCmdId, listOf({ id: Int -> buildClear(id) }, { id: Int -> buildCommit(id) }))

    private fun numbered(first: Int, makers: List<(Int) -> ByteArray>): List<ByteArray> {
        var id = if (first in 1..255) first else 1
        return makers.map { mk -> mk(id).also { id = Commands.nextCmdId(id) } }
    }

    // The 'Instant readout' key of VictronConnect: 32 hex characters, blanks and a leading 0x are ignored.
    // Empty text clears the key on the device.
    fun parseVictronKey(text: String?): VictronKeyInput {
        val s = (text ?: "").replace(Regex("[\\s\\p{Z}]+"), "").replace(Regex("^0[xX]"), "")
        if (s.isEmpty()) return VictronKeyInput.Clear
        if (!VICTRON_KEY_RE.matches(s)) return VictronKeyInput.Invalid(SetupErrorKind.VICTRON_HEX)
        val key = ByteArray(16) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        if (key.all { it == 0.toByte() }) return VictronKeyInput.Invalid(SetupErrorKind.VICTRON_ZERO)
        return VictronKeyInput.Key(key)
    }

    // How to read the answer to one setup command. null result = the link dropped without an answer.
    fun verdict(r: CommandResult?): SetupVerdict = when {
        r == null -> SetupVerdict.NO_ANSWER
        r.stage == Stage.DONE && r.result == CmdResult.OK -> SetupVerdict.OK
        r.stage != Stage.FAILED && r.stage != Stage.DONE -> SetupVerdict.PENDING
        r.result == CmdResult.BUSY -> SetupVerdict.BUSY
        r.result == CmdResult.UNSUPPORTED -> SetupVerdict.UNSUPPORTED
        r.result == CmdResult.NOT_ADOPTED -> SetupVerdict.NOT_ADOPTED
        else -> SetupVerdict.FAILED
    }
}

// code: the 10 character setup code as typed. bleKey and loraKey: the keys derived from the stored passphrase, or null.
class SetupForm(val code: String = "", val bleKey: ByteArray? = null, val loraKey: ByteArray? = null) {
    fun copy(code: String = this.code, bleKey: ByteArray? = this.bleKey, loraKey: ByteArray? = this.loraKey) = SetupForm(code, bleKey, loraKey)
}

enum class SetupErrorKind { CODE_MISSING, CODE_CHARS, CODE_LENGTH, NOTHING, VICTRON_HEX, VICTRON_ZERO }

// field: code, none, victron. args by kind: CODE_CHARS (bad characters), CODE_LENGTH (length, wanted).
class SetupError(val field: String, val kind: SetupErrorKind, vararg val args: String)

enum class StepKind { LORA_KEY, BLE_KEY }

class SetupStep(val kind: StepKind, val type: Int, val payload: ByteArray)

sealed interface VictronKeyInput {
    object Clear : VictronKeyInput
    class Key(val key: ByteArray) : VictronKeyInput
    class Invalid(val kind: SetupErrorKind) : VictronKeyInput
}

enum class SetupVerdict { OK, PENDING, NO_ANSWER, BUSY, UNSUPPORTED, NOT_ADOPTED, FAILED }
