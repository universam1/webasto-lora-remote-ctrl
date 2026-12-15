package webasto.protocol

// Command frames, before sealing: [op u8][cmdId u8][args]. cmdId is 1..255.
object Commands {
    private fun checkId(cmdId: Int) = require(cmdId in 1..255) { "cmdId must be 1..255" }

    // TimeSet: [epoch u32 LE], seconds since 1970 UTC; out of range values are clamped like the PWA does.
    fun timeSet(cmdId: Int, epochS: Long): ByteArray {
        checkId(cmdId)
        val e = epochS.coerceIn(0L, 0xFFFFFFFFL)
        return byteArrayOf(Proto.OP_TIME_SET.toByte(), cmdId.toByte()) + ByteArray(4) { (e ushr (8 * it)).toByte() }
    }

    fun tripsGet(cmdId: Int): ByteArray {
        checkId(cmdId)
        return byteArrayOf(Proto.OP_TRIPS_GET.toByte(), cmdId.toByte())
    }

    fun nextCmdId(id: Int): Int = if (id >= 255 || id < 1) 1 else id + 1
}

object Stage { const val QUEUED = 0; const val SENT = 1; const val ACKED = 2; const val DONE = 3; const val FAILED = 4 }

// Result (sealed on the Result characteristic): [cmdId][stage][result][detail]
class CommandResult(val cmdId: Int, val stage: Int, val result: Int, val detail: Int) {
    val final: Boolean get() = stage == Stage.DONE || stage == Stage.FAILED
}

fun parseResult(b: ByteArray): CommandResult? {
    if (b.size < 4) return null
    return CommandResult(b.u8(0), b.u8(1), b.u8(2), b.u8(3))
}
