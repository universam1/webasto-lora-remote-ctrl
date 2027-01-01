package webasto.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LightTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private val defaults = listOf(3000, 3000, 2000, 2000, 28, 10, 120, 300, 120, 1, 1320, 420, 1500, 1500)

    // The firmware defaults (light_logic.h Settings) in a 53 byte frame, on, manual, level 2500.
    private val frame = ByteArray(53).also { b ->
        bytes(1, 0x05, 0xC4, 0x09).copyInto(b)
        defaults.forEachIndexed { i, v ->
            b[4 + 2 * i] = v.toByte()
            b[5 + 2 * i] = (v shr 8).toByte()
        }
    }

    @Test
    fun statusIsParsed() {
        val s = assertNotNull(parseLightStatus(frame))
        assertTrue(s.on && s.manual)
        assertFalse(s.doorOpen || s.doorBlocked)
        assertEquals(2500, s.level)
        assertEquals(defaults, LightSetting.entries.map { s[it] })
        assertTrue(s.hasNight)
        assertEquals(3000, s.campLevel)
        assertEquals(1500, assertNotNull(parseLightStatus(frame.copyOf().also { it[1] = 0x10 })).campLevel)
        val door = assertNotNull(parseLightStatus(frame.copyOf().also { it[1] = 0x0A }))
        assertTrue(door.doorOpen && door.doorBlocked)
        assertFalse(door.on || door.manual)
    }

    @Test
    fun shortOrForeignFramesAreRefused() {
        assertNull(parseLightStatus(frame.copyOf(23)))
        assertNull(parseLightStatus(frame.copyOf().also { it[0] = 2 }))
    }

    @Test
    fun commandsHaveTheFirmwareLayout() {
        assertContentEquals(bytes(0x40, 7, 1, 0x10, 0x27), Commands.lightSet(7, 10000))
        assertContentEquals(bytes(0x40, 7, 1, 0, 0), Commands.lightSet(7, 0))
        assertContentEquals(bytes(0x40, 7, 2), Commands.lightToggle(7))
        assertContentEquals(bytes(0x40, 7, 3), Commands.lightFull(7))
        assertContentEquals(bytes(0x40, 7, 5, 0x00, 0xF1, 0x53, 0x65), Commands.lightClock(7, 1700000000L))
        assertContentEquals(bytes(0x40, 7, 4, 10, 0xF4, 0x01), Commands.lightConfig(7, LightSetting.MIN_PULSE, 500))
        assertFailsWith<IllegalArgumentException> { Commands.lightSet(7, 10001) }
        assertFailsWith<IllegalArgumentException> { Commands.lightConfig(7, LightSetting.GAMMA, 9) }
    }

    @Test
    fun settingValuesAreTypedInDisplayUnits() {
        assertEquals("0.01", LightSetting.DOOR_LEVEL.format(1))
        assertEquals("30,00", LightSetting.DOOR_LEVEL.format(3000, ','))
        assertEquals("2.8", LightSetting.GAMMA.format(28))
        assertEquals("300", LightSetting.MIN_PULSE_HZ.format(300))
        assertEquals(1, LightSetting.DOOR_LEVEL.parse(" 0,01 "))
        assertEquals(10000, LightSetting.CAMP_LEVEL.parse("100"))
        assertEquals(28, LightSetting.GAMMA.parse("2.8"))
        for (bad in listOf("", "0", "100.01", "0.001", "-1", "1e1", "x")) assertNull(LightSetting.DOOR_LEVEL.parse(bad), bad)
        assertNull(LightSetting.MIN_PULSE_HZ.parse("99"))
        assertEquals("7:05", LightSetting.NIGHT_END.format(425))
        assertEquals(1320, LightSetting.NIGHT_START.parse("22:00"))
        for (bad in listOf("24:00", "7", "7:60")) assertNull(LightSetting.NIGHT_START.parse(bad), bad)
    }

    @Test
    fun otaAndInfoRoles() {
        assertEquals(3, Ota.roleOf(Role.LIGHT))
        Commands.otaStart(1, Ota.ROLE_LIGHT, 0, 10, 10, ByteArray(32), 1024)
        assertEquals("Light", Info(Role.LIGHT, Transport.NONE, "x").roleName)
    }
}
