package webasto.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommandsTest {
    // Expected bytes come from pwa/parser.js encodeCommand (node), no vectors exist for these ops.
    @Test
    fun timeSetMatchesPwaEncoder() {
        assertEquals("080100f15365", hex(Commands.timeSet(1, 1700000000L)))
        assertEquals("08ffffffffff", hex(Commands.timeSet(255, 4294967295L)))
        assertEquals("080200000000", hex(Commands.timeSet(2, -5)), "clamped at 0")
        assertEquals("08ffffffffff", hex(Commands.timeSet(255, 1L shl 40)), "clamped at u32 max")
    }

    @Test
    fun tripsGetMatchesPwaEncoder() {
        assertEquals("2009", hex(Commands.tripsGet(9)))
    }

    @Test
    fun cmdIdRange() {
        assertFailsWith<IllegalArgumentException> { Commands.tripsGet(0) }
        assertFailsWith<IllegalArgumentException> { Commands.timeSet(256, 0) }
        assertEquals(1, Commands.nextCmdId(0))
        assertEquals(2, Commands.nextCmdId(1))
        assertEquals(1, Commands.nextCmdId(255))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun resultVector() {
        val v = Vectors.root["result"] as Map<String, Any?>
        val r = assertNotNull(parseResult(unhex(v["hex"] as String)))
        assertEquals((v["cmdId"] as Long).toInt(), r.cmdId)
        assertEquals((v["stage"] as Long).toInt(), r.stage)
        assertEquals((v["result"] as Long).toInt(), r.result)
        assertEquals((v["detail"] as Long).toInt(), r.detail)
        assertTrue(r.final)
        assertNull(parseResult(ByteArray(3)))
    }
}
