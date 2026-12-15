package webasto.protocol

// Little endian readers; Kotlin bytes are signed, so every read masks.
internal fun ByteArray.u8(o: Int): Int = this[o].toInt() and 0xFF
internal fun ByteArray.i8(o: Int): Int = this[o].toInt()
internal fun ByteArray.u16(o: Int): Int = u8(o) or (u8(o + 1) shl 8)
internal fun ByteArray.i16(o: Int): Int = u16(o).toShort().toInt()
internal fun ByteArray.u24(o: Int): Int = u16(o) or (u8(o + 2) shl 16)
internal fun ByteArray.u32(o: Int): Long = u16(o).toLong() or (u16(o + 2).toLong() shl 16)
