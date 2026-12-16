package webasto.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OtaTest {
    @Test
    fun otaStartEncodesTheContractLayout() {
        val sha = ByteArray(32) { (it + 1).toByte() }
        val f = Commands.otaStart(7, Ota.ROLE_SENDER, Ota.FLAG_ZLIB, 0x0A0B0C0DL, 0x01020304L, sha, 16384)
        assertEquals(2 + 45, f.size)
        assertEquals(Proto.OP_BULK, f[0].toInt())
        assertEquals(7, f[1].toInt())
        assertEquals(Bulk.SUB_OTA_START, f[2].toInt())
        assertEquals(2, f[3].toInt())
        assertEquals(1, f[4].toInt())
        assertEquals("0d0c0b0a", f.copyOfRange(5, 9).joinToString("") { "%02x".format(it) })
        assertEquals("04030201", f.copyOfRange(9, 13).joinToString("") { "%02x".format(it) })
        assertContentEquals(sha, f.copyOfRange(13, 45))
        assertEquals("0040", f.copyOfRange(45, 47).joinToString("") { "%02x".format(it) })
    }

    @Test
    fun otaStartRefusesWhatTheDeviceWouldRefuse() {
        val sha = ByteArray(32)
        assertFailsWith<IllegalArgumentException> { Commands.otaStart(1, 0, 1, 10, 10, sha, 100) }
        assertFailsWith<IllegalArgumentException> { Commands.otaStart(1, 3, 1, 10, 10, sha, 100) }
        assertFailsWith<IllegalArgumentException> { Commands.otaStart(1, 1, 2, 10, 10, sha, 100) }
        assertFailsWith<IllegalArgumentException> { Commands.otaStart(1, 1, 1, 0, 10, sha, 100) }
        assertFailsWith<IllegalArgumentException> { Commands.otaStart(1, 1, 1, 10, 0, sha, 100) }
        assertFailsWith<IllegalArgumentException> { Commands.otaStart(1, 1, 1, 10, 10, ByteArray(31), 100) }
        assertFailsWith<IllegalArgumentException> { Commands.otaStart(1, 1, 1, 10, 10, sha, 0) }
        assertFailsWith<IllegalArgumentException> { Commands.otaStart(0, 1, 1, 10, 10, sha, 100) }
    }

    @Test
    fun otaFinishHasNoArgs() {
        assertContentEquals(byteArrayOf(0x38, 9, 3), Commands.otaFinish(9))
    }

    @Test
    fun theInfoRoleMapsToTheOtaRole() {
        assertEquals(Ota.ROLE_RECEIVER, Ota.roleOf(Role.RECEIVER))
        assertEquals(Ota.ROLE_SENDER, Ota.roleOf(Role.SENDER))
        assertNull(Ota.roleOf(7))
    }

    @Test
    fun theTimeoutGrowsWithTheSize() {
        assertTrue(Ota.timeoutMs(1_000_000) > Ota.timeoutMs(100_000))
        // 1 MB at the worst assumed speed still has more than the measured 16 s.
        assertTrue(Ota.timeoutMs(1_000_000) >= 60_000)
    }

    @Test
    fun versionsParseWithTagPrefixAndDescribeSuffix() {
        assertEquals("2.24.0", FwVersion.release("v2.24.0"))
        assertEquals("2.24.0", FwVersion.release("2.24.0-3-g1a2b3c4-dirty"))
        assertNull(FwVersion.parse("dev"))
        assertNull(FwVersion.parse(null))
        assertNull(FwVersion.parse("2.24"))
        assertTrue(FwVersion.parse("2.24.0-3-gabc")!!.ahead)
        assertFalse(FwVersion.parse("2.24.0")!!.ahead)
    }

    @Test
    fun updateIsOfferedOnlyForANewerTriple() {
        assertTrue(FwVersion.isUpdate("2.23.5", "v2.24.0"))
        assertTrue(FwVersion.isUpdate("2.9.0", "v2.10.0"))
        assertTrue(FwVersion.isUpdate("1.99.99", "v2.0.0"))
        assertFalse(FwVersion.isUpdate("2.24.0", "v2.24.0"))
        assertFalse(FwVersion.isUpdate("2.25.0", "v2.24.0"))
        // A build after the tag is not older than the tag.
        assertFalse(FwVersion.isUpdate("2.24.0-3-g1a2b3c4", "v2.24.0"))
        assertTrue(FwVersion.isUpdate("2.23.0-3-g1a2b3c4-dirty", "v2.24.0"))
        // Unreadable installed version: offer; unreadable release: never.
        assertTrue(FwVersion.isUpdate("0.0.0-unknown", "v2.24.0"))
        assertTrue(FwVersion.isUpdate("?", "v2.24.0"))
        assertTrue(FwVersion.isUpdate(null, "v2.24.0"))
        assertFalse(FwVersion.isUpdate("2.24.0", "nightly"))
        assertFalse(FwVersion.isUpdate("2.24.0", null))
    }
}
