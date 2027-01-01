package webasto.protocol

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class KeyxTest {
    private fun private(hex: String): ECPrivateKey {
        val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        return KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(hex, 16), params)) as ECPrivateKey
    }

    // Keys and shared x (d6840f6b...) of RFC 5903 section 8.1; client = initiator. Kp computed outside this code.
    private val client = private("c88f01f510d9ac3f70a292daa2316de544e9aab8afe84049c62a9c57862d1433")
    private val clientPub = unhex(
        "04dad0b65394221cf9b051e1feca5787d098dfe637fc90b9ef945d0c3772581180" +
            "5271a0461cdb8252d61f1c456fa3e59ab1f45b33accf5f58389e0577b8990bb3",
    )
    private val devicePub = unhex(
        "04d12dfb5289c8d4f81208b70270398c342296970a0bccb74c736fc7554494bf63" +
            "56fbf3ca366cc23e8157854c13c58d6aac23f046ada30f8353e74f33039872ab",
    )

    @Test
    fun theKeyDerivationMatchesTheVector() {
        assertContentEquals(
            unhex("326ad9a7b576815e8ce5429ef12de48260bfc1de4e4fbceb7b9cfa22da7fef3b"),
            Keyx.derive(client, clientPub, devicePub),
        )
    }

    @Test
    fun aKeyThatIsNoPointIsRefused() {
        assertNull(Keyx.derive(client, clientPub, devicePub.copyOf().also { it[64] = (it[64] + 1).toByte() }))
        assertNull(Keyx.derive(client, clientPub, devicePub.copyOf(64)))
    }

    @Test
    fun theExchangeSendsSixtySixBytesAndTakesOnlyAKeyAnswer() {
        val kx = KeyExchange()
        assertEquals(66, kx.message.size)
        assertEquals(6, kx.message[0].toInt())
        assertEquals(4, kx.message[1].toInt())
        assertNotNull(kx.key(byteArrayOf(6) + devicePub))
        assertNull(kx.key(byteArrayOf(Proto.FAIL.toByte())))
    }
}
