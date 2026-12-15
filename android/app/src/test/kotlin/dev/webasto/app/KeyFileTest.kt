package dev.webasto.app

import java.io.File
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import webasto.protocol.deriveKey

class KeyFileTest {
    @get:Rule val tmp = TemporaryFolder()

    private val wrap = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val other = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
    private fun file() = File(tmp.root, "sub/ble.key")

    @Test
    fun roundTripAndFormat() {
        val k = deriveKey("a passphrase of 12+")
        val kf = KeyFile(file()) { wrap }
        assertFalse(kf.exists())
        kf.save(k)
        assertTrue(kf.exists())
        assertContentEquals(k, kf.load())

        val b = file().readBytes()
        assertEquals(1, b[0].toInt())
        assertEquals(12, b[1].toInt())
        assertEquals(2 + 12 + 32 + 16, b.size)
        assertFalse(b.copyOfRange(14, 46).contentEquals(k))
    }

    @Test
    fun eachSaveUsesAFreshIv() {
        val kf = KeyFile(file()) { wrap }
        kf.save(ByteArray(32))
        val first = file().readBytes().copyOfRange(2, 14)
        kf.save(ByteArray(32))
        assertFalse(first.contentEquals(file().readBytes().copyOfRange(2, 14)))
    }

    @Test
    fun wrongWrappingKeyOrChangedFileGivesNull() {
        KeyFile(file()) { wrap }.save(ByteArray(32) { 7 })
        assertNull(KeyFile(file()) { other }.load())

        val b = file().readBytes()
        b[b.size - 1] = (b[b.size - 1].toInt() xor 1).toByte()
        file().writeBytes(b)
        assertNull(KeyFile(file()) { wrap }.load())
    }

    @Test
    fun missingOrUnknownFormatGivesNull() {
        val kf = KeyFile(file()) { wrap }
        assertNull(kf.load())
        file().parentFile!!.mkdirs()
        file().writeBytes(byteArrayOf(2, 12) + ByteArray(60))
        assertNull(kf.load())
    }

    @Test
    fun deleteRemovesTheFile() {
        val kf = KeyFile(file()) { wrap }
        kf.save(ByteArray(32))
        kf.delete()
        assertFalse(kf.exists())
    }
}
