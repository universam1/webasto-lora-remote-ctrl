package webasto.protocol

// Device setup over BLE (pwa/setup.js): payload encoders, validation and the setup flow as data.
// Secrets (keys, passwords) only pass through these functions; nothing is logged or stored here.

object Setup {
    const val TYPE_LORA = 1
    const val TYPE_BLE = 2
    const val TYPE_WIFI = 3
    const val TYPE_MQTT = 4

    const val ALPHABET = Proto.PASSPHRASE_ALPHABET
    const val CODE_LEN = 10
    const val MAX_CMD = 224 // plaintext of one command, op and cmdId included

    const val LIM_SSID = 32
    const val LIM_USER = 64
    const val LIM_PASSWORD = 64
    const val LIM_ANON = 32
    const val LIM_BROKER = 64

    private val CODE_RE = Regex("^[$ALPHABET]{$CODE_LEN}$")
    private val SEPARATORS = Regex("[\\s\\p{Z}-]+")
    private val VICTRON_KEY_RE = Regex("^[0-9a-fA-F]{32}$")

    fun normalizeCode(s: String?): String = (s ?: "").replace(SEPARATORS, "").uppercase(java.util.Locale.ROOT)
    fun validCode(s: String?): Boolean = CODE_RE.matches(normalizeCode(s))

    fun utf8Len(s: String?): Int = (s ?: "").toByteArray(Charsets.UTF_8).size

    // [len u8][utf8 bytes]; throws above max bytes.
    fun encodeString(s: String?, max: Int): ByteArray {
        val b = (s ?: "").toByteArray(Charsets.UTF_8)
        require(b.size <= max) { "text longer than $max bytes" }
        return byteArrayOf(b.size.toByte()) + b
    }

    // Slot 0 is WPA2-Enterprise (PEAP: user, anonymousId), slots 1 and 2 are WPA2-PSK (user and anonymousId stay empty).
    fun encodeWifiSlot(slot: Int, w: WifiInput): ByteArray {
        require(slot in 0..2) { "invalid WLAN slot $slot" }
        val peap = slot == 0
        return byteArrayOf(slot.toByte()) + encodeString(w.ssid, LIM_SSID) + encodeString(if (peap) w.user else "", LIM_USER) +
            encodeString(w.password, LIM_PASSWORD) + encodeString(if (peap) w.anonymousId else "", LIM_ANON)
    }

    // 1..65535 as digits only (at most 5), else 0.
    fun parsePort(p: String?): Int {
        val s = (p ?: "").trim()
        if (!Regex("^\\d{1,5}$").matches(s)) return 0
        val n = s.toInt()
        return if (n in 1..65535) n else 0
    }

    fun encodeMqtt(m: MqttInput): ByteArray {
        val port = parsePort(m.port)
        require(port != 0) { "MQTT: port 1 to 65535" }
        require(utf8Len(m.broker) >= 1) { "MQTT: broker missing" }
        return byteArrayOf(port.toByte(), (port shr 8).toByte()) + encodeString(m.broker, LIM_BROKER) +
            encodeString(m.user, LIM_USER) + encodeString(m.password, LIM_PASSWORD)
    }

    // [op][cmdId][args], at most MAX_CMD bytes.
    fun encodeCommand(op: Int, cmdId: Int, args: ByteArray = ByteArray(0)): ByteArray {
        require(cmdId in 1..255) { "invalid command id $cmdId" }
        require(2 + args.size <= MAX_CMD) { "command longer than $MAX_CMD bytes" }
        return byteArrayOf(op.toByte(), cmdId.toByte()) + args
    }

    // Arguments of ProvSet and NetSet: [type][payload]. LoRa key exactly 16 bytes, BLE key exactly 32.
    fun setArgs(type: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        require(!(type == TYPE_LORA && payload.size != Proto.LORA_KEY_LEN)) { "LoRa key: exactly 16 bytes" }
        require(!(type == TYPE_BLE && payload.size != Proto.KEY_LEN)) { "BLE key: exactly 32 bytes" }
        require(type in TYPE_LORA..TYPE_MQTT) { "unknown type $type" }
        return byteArrayOf(type.toByte()) + payload
    }

    fun buildSet(cmdId: Int, type: Int, payload: ByteArray): ByteArray = encodeCommand(Proto.OP_PROV_SET, cmdId, setArgs(type, payload))
    fun buildClear(cmdId: Int): ByteArray = encodeCommand(Proto.OP_PROV_CLEAR, cmdId)
    fun buildCommit(cmdId: Int): ByteArray = encodeCommand(Proto.OP_PROV_COMMIT, cmdId)
    fun buildNetSet(cmdId: Int, type: Int, payload: ByteArray): ByteArray = encodeCommand(Proto.OP_NET_SET, cmdId, setArgs(type, payload))
    fun buildNetCommit(cmdId: Int): ByteArray = encodeCommand(Proto.OP_NET_COMMIT, cmdId)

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

    private fun filledWifi(w: WifiInput?) = w != null && w.ssid.isNotEmpty()
    private fun filledMqtt(m: MqttInput?) = m != null && m.broker.isNotEmpty()

    // Blanks at the edges of names (SSID, users, broker, port) come from phone keyboards and break the login.
    // Passwords stay as typed: a blank can be part of them.
    fun cleanForm(f: SetupForm): SetupForm = f.copy(
        wifi = List(3) { i ->
            val w = f.wifi.getOrNull(i) ?: WifiInput()
            w.copy(ssid = w.ssid.trim(), user = w.user.trim(), anonymousId = w.anonymousId.trim())
        },
        mqtt = f.mqtt.copy(broker = f.mqtt.broker.trim(), user = f.mqtt.user.trim(), port = f.mqtt.port.trim()),
    )

    // Errors of the WLAN and MQTT fields only (form already cleaned). Field keys: ssid0..2, user0, anon0, pass0..2,
    // broker, port, muser, mpass.
    private fun netErrors(f: SetupForm): List<SetupError> {
        val errs = mutableListOf<SetupError>()
        fun limit(field: String, where: String, key: SetupLimit, value: String, max: Int) {
            if (utf8Len(value) > max) errs.add(SetupError(field, SetupErrorKind.TOO_LONG, where, key.name, max.toString()))
        }
        for (i in 0 until 3) {
            val w = f.wifi.getOrNull(i) ?: WifiInput()
            val where = "WLAN ${i + 1}"
            if (w.ssid.isEmpty()) {
                if (w.password.isNotEmpty() || (i == 0 && (w.user.isNotEmpty() || w.anonymousId.isNotEmpty()))) {
                    errs.add(SetupError("ssid$i", SetupErrorKind.SSID_MISSING, (i + 1).toString()))
                }
                continue
            }
            limit("ssid$i", where, SetupLimit.SSID, w.ssid, LIM_SSID)
            limit("pass$i", where, SetupLimit.PASSWORD, w.password, LIM_PASSWORD)
            if (i == 0) {
                limit("user0", where, SetupLimit.USER, w.user, LIM_USER)
                limit("anon0", where, SetupLimit.ANONYMOUS_ID, w.anonymousId, LIM_ANON)
            }
        }
        val m = f.mqtt
        if (m.broker.isEmpty()) {
            if (m.user.isNotEmpty() || m.password.isNotEmpty()) errs.add(SetupError("broker", SetupErrorKind.BROKER_MISSING))
        } else {
            limit("broker", "MQTT", SetupLimit.BROKER, m.broker, LIM_BROKER)
            limit("muser", "MQTT", SetupLimit.USER, m.user, LIM_USER)
            limit("mpass", "MQTT", SetupLimit.PASSWORD, m.password, LIM_PASSWORD)
            if (parsePort(m.port) == 0) errs.add(SetupError("port", SetupErrorKind.PORT))
        }
        return errs
    }

    private fun filledNet(f: SetupForm) = filledMqtt(f.mqtt) || f.wifi.any { filledWifi(it) }

    // Whole setup form. The code error comes last: everything else can be filled in before the device window opens.
    fun validate(form: SetupForm): List<SetupError> {
        val f = cleanForm(form)
        val errs = netErrors(f).toMutableList()
        if (errs.isEmpty() && !(f.loraKey != null || f.bleKey != null || filledNet(f))) errs.add(SetupError("none", SetupErrorKind.NOTHING))
        return errs + codeErrors(f.code)
    }

    // WLAN and MQTT on a connected device: no code, no keys.
    fun validateNet(form: SetupForm): List<SetupError> {
        val f = cleanForm(form)
        val errs = netErrors(f).toMutableList()
        if (errs.isEmpty() && !filledNet(f)) errs.add(SetupError("none", SetupErrorKind.NOTHING))
        return errs
    }

    // ---------- flow as data ----------

    // The steps for a validated form. Role sender: MQTT is skipped (WLAN is used for firmware updates).
    // bleKey: the derived K or null. Order: LoRa key, WLAN slots, MQTT, BLE key.
    fun buildSteps(f: SetupForm, role: Int, bleKey: ByteArray?): SetupPlan {
        val steps = mutableListOf<SetupStep>()
        var skipped = false
        f.loraKey?.let { steps.add(SetupStep(StepKind.LORA_KEY, TYPE_LORA, it)) }
        for (i in 0 until 3) {
            val w = f.wifi.getOrNull(i)
            if (!filledWifi(w)) continue
            steps.add(SetupStep(StepKind.WIFI, TYPE_WIFI, encodeWifiSlot(i, w!!), slot = i))
        }
        if (filledMqtt(f.mqtt)) {
            if (role == Role.SENDER) skipped = true else steps.add(SetupStep(StepKind.MQTT, TYPE_MQTT, encodeMqtt(f.mqtt)))
        }
        if (bleKey != null) steps.add(SetupStep(StepKind.BLE_KEY, TYPE_BLE, bleKey))
        return SetupPlan(steps, skipped)
    }

    // Frames of a setup on a provisioning connection: ProvSet per step, then ProvCommit.
    // Command ids count up from firstCmdId with the usual wrap (never 0).
    fun setupFrames(plan: SetupPlan, firstCmdId: Int): List<ByteArray> =
        numbered(firstCmdId, plan.steps.map { st -> { id: Int -> encodeCommand(Proto.OP_PROV_SET, id, setArgs(st.type, st.payload)) } } +
            { id: Int -> buildCommit(id) })

    // Frames of a WLAN and MQTT change on a normal connection: NetSet per step, then NetCommit. Keys are never sent.
    fun netFrames(plan: SetupPlan, firstCmdId: Int): List<ByteArray> =
        numbered(firstCmdId, plan.steps.map { st -> { id: Int -> buildNetSet(id, st.type, st.payload) } } + { id: Int -> buildNetCommit(id) })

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

class WifiInput(val ssid: String = "", val user: String = "", val password: String = "", val anonymousId: String = "") {
    fun copy(ssid: String = this.ssid, user: String = this.user, password: String = this.password, anonymousId: String = this.anonymousId) =
        WifiInput(ssid, user, password, anonymousId)
}

// port as typed (digits).
class MqttInput(val broker: String = "", val port: String = "", val user: String = "", val password: String = "") {
    fun copy(broker: String = this.broker, port: String = this.port, user: String = this.user, password: String = this.password) =
        MqttInput(broker, port, user, password)
}

// code: the 10 character setup code as typed. bleKey and loraKey: the keys derived from the stored passphrase, or null.
class SetupForm(
    val code: String = "", val bleKey: ByteArray? = null, val loraKey: ByteArray? = null,
    val wifi: List<WifiInput> = List(3) { WifiInput() }, val mqtt: MqttInput = MqttInput(),
) {
    fun copy(
        code: String = this.code, bleKey: ByteArray? = this.bleKey, loraKey: ByteArray? = this.loraKey,
        wifi: List<WifiInput> = this.wifi, mqtt: MqttInput = this.mqtt,
    ) = SetupForm(code, bleKey, loraKey, wifi, mqtt)
}

enum class SetupErrorKind { CODE_MISSING, CODE_CHARS, CODE_LENGTH, SSID_MISSING, BROKER_MISSING, PORT, TOO_LONG, NOTHING, VICTRON_HEX, VICTRON_ZERO }
enum class SetupLimit { SSID, USER, PASSWORD, ANONYMOUS_ID, BROKER }

// field: ssid0..2, user0, anon0, pass0..2, broker, port, muser, mpass, none, code.
// args by kind: CODE_CHARS (bad characters), CODE_LENGTH (length, wanted), SSID_MISSING (slot number),
// TOO_LONG (place, limit name, max bytes).
class SetupError(val field: String, val kind: SetupErrorKind, vararg val args: String)

enum class StepKind { LORA_KEY, WIFI, MQTT, BLE_KEY }

// slot: WLAN slot 0..2 for WIFI, else -1.
class SetupStep(val kind: StepKind, val type: Int, val payload: ByteArray, val slot: Int = -1)

class SetupPlan(val steps: List<SetupStep>, val skippedMqtt: Boolean)

sealed interface VictronKeyInput {
    object Clear : VictronKeyInput
    class Key(val key: ByteArray) : VictronKeyInput
    class Invalid(val kind: SetupErrorKind) : VictronKeyInput
}

enum class SetupVerdict { OK, PENDING, NO_ANSWER, BUSY, UNSUPPORTED, NOT_ADOPTED, FAILED }
