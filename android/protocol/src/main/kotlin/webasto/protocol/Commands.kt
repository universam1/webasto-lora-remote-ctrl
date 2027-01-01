package webasto.protocol

// Command frames, before sealing: [op u8][cmdId u8][args]. cmdId is 1..255.
object Commands {
    const val TX_DBM_MIN = 2
    const val TX_DBM_MAX = 20
    const val TX_DBM_DEFAULT = 10
    const val TX_DBM_LEGAL = 10
    val TX_QUICK = listOf(2, 10, 20)

    private const val CONSOLE_MAX = 32

    private fun checkId(cmdId: Int) = require(cmdId in 1..255) { "cmdId must be 1..255" }

    private fun frame(op: Int, cmdId: Int, vararg args: Int): ByteArray {
        checkId(cmdId)
        return ByteArray(2 + args.size) { if (it == 0) op.toByte() else if (it == 1) cmdId.toByte() else args[it - 2].toByte() }
    }

    fun heat(cmdId: Int): ByteArray = frame(Proto.OP_HEAT, cmdId)
    fun stop(cmdId: Int): ByteArray = frame(Proto.OP_STOP, cmdId)
    fun climateOff(cmdId: Int): ByteArray = frame(Proto.OP_CLIMATE_OFF, cmdId)
    fun query(cmdId: Int): ByteArray = frame(Proto.OP_QUERY, cmdId)

    // [targetC u8][durationMin u16 LE]. Clamped to what the firmware accepts (lib/ble_gatt/ble_cmd.h): target 10..24,
    // duration 10..480.
    fun climateSet(cmdId: Int, targetC: Int, durationMin: Int): ByteArray {
        val t = targetC.coerceIn(10, 24)
        val d = durationMin.coerceIn(10, 480)
        return frame(Proto.OP_CLIMATE_SET, cmdId, t, d and 255, d shr 8)
    }

    // [dbm u8 2..20]; throws for anything else.
    fun txPower(cmdId: Int, dbm: Int): ByteArray {
        require(isTxDbm(dbm)) { "invalid TX power $dbm" }
        return frame(Proto.OP_TX_POWER, cmdId, dbm)
    }

    // Value 0 is Auto.
    fun txPowerAuto(cmdId: Int): ByteArray = frame(Proto.OP_TX_POWER, cmdId, 0)

    // [maxAgeMin u16 LE, 0 = everything], clamped to 0..65535. Receiver only.
    fun historyGet(cmdId: Int, maxAgeMin: Int = 0): ByteArray {
        val m = maxAgeMin.coerceIn(0, 65535)
        return frame(Proto.OP_HISTORY_GET, cmdId, m and 255, m shr 8)
    }

    // TimeSet: [epoch u32 LE], seconds since 1970 UTC; out of range values are clamped.
    fun timeSet(cmdId: Int, epochS: Long): ByteArray {
        checkId(cmdId)
        val e = epochS.coerceIn(0L, 0xFFFFFFFFL)
        return byteArrayOf(Proto.OP_TIME_SET.toByte(), cmdId.toByte()) + ByteArray(4) { (e ushr (8 * it)).toByte() }
    }

    fun tripsGet(cmdId: Int): ByteArray = frame(Proto.OP_TRIPS_GET, cmdId)

    // Bulk transfer test: [sub 1][mode u8][total u32 LE][window u16 LE]. Mode 0 sink, 1 flash. Throws for values the
    // device would not take.
    fun bulkTest(cmdId: Int, mode: Int, total: Long, window: Int): ByteArray {
        checkId(cmdId)
        require(mode == Bulk.MODE_SINK || mode == Bulk.MODE_FLASH) { "invalid bulk mode $mode" }
        require(total in 1..0xFFFFFFFFL) { "invalid bulk total $total" }
        require(window in 1..Bulk.MAX_WINDOW) { "invalid bulk window $window" }
        return byteArrayOf(Proto.OP_BULK.toByte(), cmdId.toByte(), Bulk.SUB_TEST.toByte(), mode.toByte()) +
            ByteArray(4) { (total ushr (8 * it)).toByte() } + byteArrayOf(window.toByte(), (window shr 8).toByte())
    }

    // OTA start: [sub 2][role u8][flags u8][wireSize u32 LE][imageSize u32 LE][sha256 32 bytes][window u16 LE]. role is
    // Ota.ROLE_RECEIVER, ROLE_SENDER or ROLE_LIGHT, flags bit 0 Ota.FLAG_ZLIB. sha256 is the digest of the decompressed image.
    fun otaStart(cmdId: Int, role: Int, flags: Int, wireSize: Long, imageSize: Long, sha256: ByteArray, window: Int): ByteArray {
        checkId(cmdId)
        require(role == Ota.ROLE_RECEIVER || role == Ota.ROLE_SENDER || role == Ota.ROLE_LIGHT) { "invalid ota role $role" }
        require(flags and Ota.FLAG_ZLIB.inv() == 0) { "invalid ota flags $flags" }
        require(wireSize in 1..0xFFFFFFFFL) { "invalid ota wire size $wireSize" }
        require(imageSize in 1..0xFFFFFFFFL) { "invalid ota image size $imageSize" }
        require(sha256.size == 32) { "sha256 needs 32 bytes" }
        require(window in 1..Bulk.MAX_WINDOW) { "invalid ota window $window" }
        return byteArrayOf(Proto.OP_BULK.toByte(), cmdId.toByte(), Bulk.SUB_OTA_START.toByte(), role.toByte(), flags.toByte()) +
            ByteArray(4) { (wireSize ushr (8 * it)).toByte() } + ByteArray(4) { (imageSize ushr (8 * it)).toByte() } +
            sha256 + byteArrayOf(window.toByte(), (window shr 8).toByte())
    }

    // Finishes the OTA after DONE: the device checks the hash, sets the boot partition and restarts; no args.
    fun otaFinish(cmdId: Int): ByteArray = frame(Proto.OP_BULK, cmdId, Bulk.SUB_OTA_FINISH)

    // Closes the open bulk transfer; no args.
    fun bulkAbort(cmdId: Int): ByteArray = frame(Proto.OP_BULK, cmdId, Bulk.SUB_ABORT)

    // Console line of the allow list (see normalizeConsole). The output arrives on the Log characteristic.
    // Throws for a line the firmware would refuse.
    fun console(cmdId: Int, text: String): ByteArray {
        checkId(cmdId)
        val line = requireNotNull(normalizeConsole(text)) { "unknown console command" }
        return byteArrayOf(Proto.OP_CONSOLE.toByte(), cmdId.toByte()) + line.toByteArray(Charsets.US_ASCII)
    }

    // lib/webasto_core/log_stream.h parseConsole: trimmed, lower case, single spaces, letters and digits only, at most
    // 31 characters. Allowed: status, can, can wake, txpower <min|std|power|auto|digits>. Null = refused.
    fun normalizeConsole(text: String): String? {
        val sb = StringBuilder()
        var space = false
        for (ch in text) {
            var c = ch
            if (c in 'A'..'Z') c += 32
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') { space = sb.isNotEmpty(); continue }
            if (!(c in 'a'..'z' || c in '0'..'9')) return null
            if (space) {
                if (sb.length + 1 >= CONSOLE_MAX) return null
                sb.append(' ')
                space = false
            }
            if (sb.length + 1 >= CONSOLE_MAX) return null
            sb.append(c)
        }
        val s = sb.toString()
        if (s == "status" || s == "can" || s == "can wake") return s
        if (s.startsWith("txpower ")) {
            val a = s.substring(8)
            if (a.isEmpty() || ' ' in a) return null
            if (a == "min" || a == "std" || a == "power" || a == "auto") return s
            if (a.all { it in '0'..'9' }) return s
        }
        return null
    }

    // Light: [sub u8][args] (lib/webasto_core/light_logic.h). Level 0 is off, 10000 full; throws outside the ranges.
    fun lightSet(cmdId: Int, level: Int): ByteArray {
        require(level in 0..Light.LEVEL_MAX) { "invalid light level $level" }
        return frame(Proto.OP_LIGHT, cmdId, Light.SUB_SET, level and 255, level shr 8)
    }

    fun lightToggle(cmdId: Int): ByteArray = frame(Proto.OP_LIGHT, cmdId, Light.SUB_TOGGLE)
    fun lightFull(cmdId: Int): ByteArray = frame(Proto.OP_LIGHT, cmdId, Light.SUB_FULL)

    // Local time for the night window: seconds since 1970 in the phone's time zone.
    fun lightClock(cmdId: Int, localS: Long): ByteArray =
        frame(Proto.OP_LIGHT, cmdId, Light.SUB_CLOCK, *IntArray(4) { (localS ushr (8 * it)).toInt() and 255 })

    fun lightConfig(cmdId: Int, setting: LightSetting, value: Int): ByteArray {
        require(value in setting.min..setting.max) { "invalid ${setting.name} $value" }
        return frame(Proto.OP_LIGHT, cmdId, Light.SUB_CONFIG, setting.key, value and 255, value shr 8)
    }

    fun nextCmdId(id: Int): Int = if (id >= 255 || id < 1) 1 else id + 1

    fun isTxDbm(v: Int): Boolean = v in TX_DBM_MIN..TX_DBM_MAX

    // Milliwatt for a dBm value (display only).
    fun txMilliwatt(dbm: Int): Double = Math.pow(10.0, dbm / 10.0)

    // One decimal below 10 mW (1.6, 2.5, 4.0, 6.3), whole numbers from 10 mW (10, 16, 25, 100).
    fun txMilliwattText(dbm: Int, decimal: Char = ','): String {
        val mw = txMilliwatt(dbm)
        return if (mw < 9.95) String.format(java.util.Locale.ROOT, "%.1f", mw).replace('.', decimal) else Math.round(mw).toString()
    }

    fun txNeedsConfirm(dbm: Int): Boolean = dbm > TX_DBM_LEGAL

    // Max age of the history request: the minutes since the last own sample plus 2, 0 (everything) without a sample,
    // at most maxMs.
    fun historyMaxAgeMin(lastSampleMs: Long?, nowMs: Long, maxMs: Long = 30L * 24 * 3600000): Int {
        if (lastSampleMs == null) return 0
        val min = 60000L
        var age = Math.ceil((nowMs - lastSampleMs).toDouble() / min).toLong() + 2
        if (age >= maxMs / min) age = maxMs / min
        return age.toInt()
    }
}

// State of the TX power control. current = dBm reported by the device (null = unknown),
// pending = value on the slider (null = follow current, else default), auto = TX power Auto is on.
class TxChip(val dbm: Int, val pressed: Boolean, val disabled: Boolean, val needsConfirm: Boolean)

class TxControlState(
    val current: Int?, val value: Int, val disabled: Boolean, val auto: Boolean,
    val autoPressed: Boolean, val autoDisabled: Boolean,
    val aboveLegal: Boolean, val needsConfirm: Boolean, val canSet: Boolean, val chips: List<TxChip>,
)

fun txControlState(current: Int?, pending: Int?, connected: Boolean, busy: Boolean, auto: Boolean = false): TxControlState {
    val cur = current?.takeIf { Commands.isTxDbm(it) }
    val value = pending?.takeIf { Commands.isTxDbm(it) } ?: cur ?: Commands.TX_DBM_DEFAULT
    val off = !connected || busy
    return TxControlState(
        current = cur, value = value, disabled = off, auto = auto,
        autoPressed = connected && auto, autoDisabled = off,
        aboveLegal = value > Commands.TX_DBM_LEGAL, needsConfirm = Commands.txNeedsConfirm(value),
        canSet = !off && (value != cur || auto),
        chips = Commands.TX_QUICK.map { TxChip(it, connected && !auto && cur == it, off, Commands.txNeedsConfirm(it)) },
    )
}

object Stage { const val QUEUED = 0; const val SENT = 1; const val ACKED = 2; const val DONE = 3; const val FAILED = 4 }

// CmdResult codes (lib/webasto_core/heater_types.h)
object CmdResult {
    const val PENDING = 0
    const val OK = 1
    const val OK_UNCONFIRMED = 2
    const val NOT_ADOPTED = 3
    const val UNSUPPORTED = 4
    const val BUSY = 5
    const val NO_BUS = 6
    const val BUS_OFF = 7
    const val TIMEOUT = 8
    const val LOW_MEMORY = 9
}

// Result (sealed on the Result characteristic): [cmdId][stage][result][detail]
class CommandResult(val cmdId: Int, val stage: Int, val result: Int, val detail: Int) {
    val final: Boolean get() = stage == Stage.DONE || stage == Stage.FAILED
    val done: Boolean get() = stage == Stage.DONE
    val failed: Boolean get() = stage == Stage.FAILED
    val queued: Boolean get() = stage == Stage.QUEUED
    val sent: Boolean get() = stage == Stage.SENT
    val acked: Boolean get() = stage == Stage.ACKED
}

// Null for fewer than 4 bytes. Unknown stage or result codes are kept as they are.
fun parseResult(b: ByteArray): CommandResult? {
    if (b.size < 4) return null
    return CommandResult(b.u8(0), b.u8(1), b.u8(2), b.u8(3))
}
