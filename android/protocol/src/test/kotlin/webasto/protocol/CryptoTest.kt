package webasto.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

const val PASS = "correct horse battery"
val CN = ByteArray(16) { (it + 1).toByte() }
val SN = ByteArray(16) { (0xa0 + it).toByte() }

// Reference values from Python hashlib (pbkdf2_hmac / hmac), shared with pwa/test/blecrypto.test.js.
const val REF_K = "3e77ea5eed999cfda9a8ac73ed2c99903430a1e21042c1f4e67f34fae8fa3897"
const val REF_S = "f6a9ef0cb73debf78dabb721c0835a1c"
const val REF_C = "6a4ac6785d5f3db899ef3a94f42a17c9"
const val REF_SK = "b56d4be6e014f52587193d7cc8dd89c4"

class CryptoTest {
    @Test
    fun pbkdf2MatchesRfc7914() {
        val out = pbkdf2("passwd".toByteArray(), "salt".toByteArray(), 1, 64)
        assertEquals(
            "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783",
            hex(out),
        )
    }

    @Test
    fun keyDerivationAndLabelsMatchHashlib() {
        val k = deriveKey(PASS)
        assertEquals(REF_K, hex(k))
        assertEquals(REF_S, hex(label(k, "WBS2", CN, SN).copyOf(16)))
        assertEquals(REF_C, hex(label(k, "WBC2", CN, SN).copyOf(16)))
        assertEquals(REF_SK, hex(label(k, "WBK2", CN, SN).copyOf(16)))
    }

    @Test
    fun passphraseIsEncodedAsUtf8() {
        assertEquals("0095fc5765c7ef33a7646dd4eb93fe10d1bb00b0368b1012f410c2f3abea13a0", hex(deriveKey("Pässwört-ünï€")))
    }

    // Frame produced by the firmware code (mbedtls, run on the host) for the same K, cn, sn:
    // client counter 1, command [1, 7]. Same bytes as in pwa/test/blecrypto.test.js.
    @Test
    fun sealedCommandMatchesMbedtlsVector() {
        val sk = unhex(REF_SK)
        val f = Session(sk).seal(Proto.CHR_COMMAND, byteArrayOf(1, 7))
        assertEquals("01000000dcb9380023ee0b32df63ba7c6190dceeac9d", hex(f))
    }

    private fun pair(): Pair<Session, Session> {
        val sk = unhex(REF_SK)
        return Session(sk) to Session(sk, Proto.TO_CLIENT, Proto.TO_SERVER)
    }

    @Test
    fun roundTripBothWays() {
        val (c, s) = pair()
        val f = c.seal(Proto.CHR_COMMAND, byteArrayOf(1, 7))
        assertEquals(2 + Proto.OVERHEAD, f.size)
        assertContentEquals(byteArrayOf(1, 7), s.open(Proto.CHR_COMMAND, f))
        val g = s.seal(Proto.CHR_RESULT, byteArrayOf(7, 3, 1, 0))
        assertContentEquals(byteArrayOf(7, 3, 1, 0), c.open(Proto.CHR_RESULT, g))
        val big = ByteArray(200) { it.toByte() }
        assertContentEquals(big, s.open(Proto.CHR_STATUS, c.seal(Proto.CHR_STATUS, big)))
    }

    @Test
    fun replayAndWrongCharacteristicAreRejected() {
        val (c, s) = pair()
        val f = c.seal(Proto.CHR_COMMAND, byteArrayOf(1))
        assertNotNull(s.open(Proto.CHR_COMMAND, f))
        assertNull(s.open(Proto.CHR_COMMAND, f), "replay")
        assertNull(s.open(Proto.CHR_STATUS, c.seal(Proto.CHR_COMMAND, byteArrayOf(2))), "wrong characteristic")
    }

    @Test
    fun wrongDirectionIsRejected() {
        val (c, _) = pair()
        val other = Session(unhex(REF_SK))
        assertNull(other.open(Proto.CHR_COMMAND, c.seal(Proto.CHR_COMMAND, byteArrayOf(1))))
    }

    @Test
    fun tamperedAndShortFramesAreRejectedWithoutBlocking() {
        val (c, s) = pair()
        val g = s.seal(Proto.CHR_STATUS, byteArrayOf(1, 2, 3))
        val bad = g.copyOf().also { it[5] = (it[5].toInt() xor 1).toByte() }
        assertNull(c.open(Proto.CHR_STATUS, bad))
        assertNull(c.open(Proto.CHR_STATUS, ByteArray(19)))
        assertNotNull(c.open(Proto.CHR_STATUS, s.seal(Proto.CHR_STATUS, byteArrayOf(4))), "a failed frame does not block the next one")
    }

    @Test
    fun counterZeroAndGapsAndOldCounters() {
        val (c, s) = pair()
        val f1 = c.seal(Proto.CHR_COMMAND, byteArrayOf(1))
        val f2 = c.seal(Proto.CHR_COMMAND, byteArrayOf(2))
        val f3 = c.seal(Proto.CHR_COMMAND, byteArrayOf(3))
        assertNull(s.open(Proto.CHR_COMMAND, f1.copyOf().also { it.fill(0, 0, 4) }), "counter 0")
        assertNotNull(s.open(Proto.CHR_COMMAND, f3), "gaps are allowed")
        assertNull(s.open(Proto.CHR_COMMAND, f2), "older counter")
        assertNull(s.open(Proto.CHR_COMMAND, f1), "older counter")
    }

    @Test
    fun counterRule() {
        assertFalse(acceptCounter(0, 0))
        assertTrue(acceptCounter(0, 1))
        assertTrue(acceptCounter(5, 9))
        assertFalse(acceptCounter(5, 5))
        assertTrue(acceptCounter(0xFFFFFFFEL, 0xFFFFFFFFL))
        assertFalse(acceptCounter(0xFFFFFFFFL, 0xFFFFFFFFL))
    }

    @Test
    fun counterAbove31BitsIsUnsigned() {
        val server = TestServer(unhex(REF_K), SN)
        val client = Session(unhex(REF_SK))
        server.useKey(unhex(REF_SK))
        assertContentEquals(byteArrayOf(9), client.open(Proto.CHR_STATUS, server.sealWithCounter(Proto.CHR_STATUS, byteArrayOf(9), 0x80000001L)))
        assertContentEquals(byteArrayOf(8), client.open(Proto.CHR_STATUS, server.sealWithCounter(Proto.CHR_STATUS, byteArrayOf(8), 0xFFFFFFFFL)))
        assertNull(client.open(Proto.CHR_STATUS, server.sealWithCounter(Proto.CHR_STATUS, byteArrayOf(7), 0xFFFFFFFFL)))
    }
}
