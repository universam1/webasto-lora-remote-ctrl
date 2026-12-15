package webasto.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HandshakeTest {
    private val k = unhex(REF_K)

    @Test
    fun helloIs17Bytes() {
        val h = Handshake.hello(CN)
        assertEquals(17, h.size)
        assertEquals(1, h[0].toInt())
        assertContentEquals(CN, h.copyOfRange(1, 17))
    }

    @Test
    fun serverMacAndProofMatchReference() {
        val ch = byteArrayOf(2) + SN + unhex(REF_S)
        val p = Handshake.proof(k, CN, ch)
        assertNotNull(p)
        assertEquals("03$REF_C", hex(p.message))
        assertEquals(REF_SK, hex(p.sk))
    }

    @Test
    fun fullHandshakeAndTraffic() {
        val srv = TestServer(k, SN)
        val challenge = srv.challenge(Handshake.hello(CN))
        val p = assertNotNull(Handshake.proof(k, CN, challenge))
        assertTrue(srv.verify(p.message))
        val acc = assertNotNull(Handshake.accept(p.sk, srv.ok(0, 0, "2.15.1")))
        assertEquals(0, acc.info.role)
        assertEquals(0, acc.info.transport)
        assertEquals("2.15.1", acc.info.fw)
        val s = acc.session

        val time = Commands.timeSet(1, 1700000000L)
        assertContentEquals(time, srv.open(Proto.CHR_COMMAND, s.seal(Proto.CHR_COMMAND, time)))
        val trips = Commands.tripsGet(2)
        assertContentEquals(trips, srv.open(Proto.CHR_COMMAND, s.seal(Proto.CHR_COMMAND, trips)))
        assertContentEquals(byteArrayOf(2, 3, 1, 0), s.open(Proto.CHR_RESULT, srv.seal(Proto.CHR_RESULT, byteArrayOf(2, 3, 1, 0))))
    }

    @Test
    fun okFrameUsesTheRxCounter() {
        val srv = TestServer(k, SN)
        val p = assertNotNull(Handshake.proof(k, CN, srv.challenge(Handshake.hello(CN))))
        srv.verify(p.message)
        val acc = assertNotNull(Handshake.accept(p.sk, srv.ok(1, 2, "x")))
        assertNull(acc.session.open(Proto.CHR_INFO, srv.sealWithCounter(Proto.CHR_INFO, byteArrayOf(1, 0, 0), 1)), "OK used counter 1")
        assertEquals(1, acc.info.role)
        assertEquals(2, acc.info.transport)
    }

    @Test
    fun wrongPassphraseIsRejected() {
        val srv = TestServer(k, SN)
        val other = deriveKey("another long passphrase")
        assertNull(Handshake.proof(other, CN, srv.challenge(Handshake.hello(CN))))
    }

    @Test
    fun malformedChallengeIsRejected() {
        val srv = TestServer(k, SN)
        val ch = srv.challenge(Handshake.hello(CN))
        assertNull(Handshake.proof(k, CN, ch.copyOf(32)), "short")
        assertNull(Handshake.proof(k, CN, ch + 0), "long")
        assertNull(Handshake.proof(k, CN, ch.copyOf().also { it[0] = 4 }), "wrong type")
        assertNull(Handshake.proof(k, CN, ch.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }), "wrong server nonce")
        assertNull(Handshake.proof(k, CN, ch.copyOf().also { it[32] = (it[32].toInt() xor 1).toByte() }), "wrong mac")
    }

    @Test
    fun badOkIsRejected() {
        val srv = TestServer(k, SN)
        val p = assertNotNull(Handshake.proof(k, CN, srv.challenge(Handshake.hello(CN))))
        srv.verify(p.message)
        val ok = srv.ok(0, 0, "2.15.1")
        assertNull(Handshake.accept(p.sk, byteArrayOf(5)), "FAIL")
        assertNull(Handshake.accept(p.sk, ByteArray(0)), "empty")
        assertNull(Handshake.accept(p.sk, ok.copyOf().also { it[0] = 5 }), "wrong type")
        assertNull(Handshake.accept(p.sk, ok.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }), "tampered")
        assertNull(Handshake.accept(p.sk, byteArrayOf(4) + srv.seal(Proto.CHR_STATUS, byteArrayOf(1, 0, 0))), "wrong characteristic")
        assertNull(Handshake.accept(ByteArray(16), ok), "wrong session key")
    }

    @Test
    fun infoParsing() {
        val i = assertNotNull(Handshake.parseInfo(byteArrayOf(1, 0, 1) + "2.15.1".toByteArray() + byteArrayOf(0, 9)))
        assertEquals("2.15.1", i.fw)
        assertEquals(1, i.transport)
        assertNull(Handshake.parseInfo(byteArrayOf(2, 0, 0)))
        assertNull(Handshake.parseInfo(byteArrayOf(1, 0)))
    }

    @Test
    fun randomNoncesDiffer() {
        assertEquals(16, Handshake.randomNonce().size)
        assertTrue(!Handshake.randomNonce().contentEquals(Handshake.randomNonce()))
    }
}
