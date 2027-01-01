package webasto.protocol

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

// Setup of the light without a code (docs/ble.md, lib/webasto_core/ble_session.h): on the Auth characteristic both
// sides send [6][P-256 public key, uncompressed], then Kp = SHA-256(salt || shared x || client key || device key).
object Keyx {
    const val MSG = 6
    const val PUB_LEN = 65
    const val LEN = 1 + PUB_LEN
    const val MIN_MTU = LEN + 3
    const val SALT = "webasto-prov-ecdh-v1"

    // 04 || x || y, 32 bytes each.
    fun encode(key: ECPublicKey): ByteArray = byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)

    private fun fixed(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return ByteArray(32).also { out -> b.copyInto(out, maxOf(0, 32 - b.size), maxOf(0, b.size - 32)) }
    }

    // Null when the bytes are no point of the curve.
    private fun decode(b: ByteArray, params: ECParameterSpec): java.security.PublicKey? {
        if (b.size != PUB_LEN || b[0].toInt() != 4) return null
        val x = BigInteger(1, b.copyOfRange(1, 33))
        val y = BigInteger(1, b.copyOfRange(33, 65))
        val p = (params.curve.field as ECFieldFp).p
        if (x >= p || y >= p || y.multiply(y).mod(p) != x.multiply(x).add(params.curve.a).multiply(x).add(params.curve.b).mod(p)) return null
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
    }

    // Kp as the client computes it; null for a bad device key.
    fun derive(private: ECPrivateKey, clientPub: ByteArray, devicePub: ByteArray): ByteArray? {
        val z = try {
            val peer = decode(devicePub, private.params) ?: return null
            KeyAgreement.getInstance("ECDH").run {
                init(private)
                doPhase(peer, true)
                generateSecret()
            }
        } catch (e: GeneralSecurityException) {
            return null
        }
        return MessageDigest.getInstance("SHA-256").run {
            update(SALT.toByteArray(Charsets.US_ASCII))
            update(z)
            update(clientPub)
            update(devicePub)
            digest()
        }.also { z.fill(0) }
    }
}

// The client side of one exchange with a fresh key pair: send message, then key(answer).
class KeyExchange {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val pub = Keyx.encode(pair.public as ECPublicKey)
    val message: ByteArray = byteArrayOf(Keyx.MSG.toByte()) + pub

    // Null for anything but [6][valid key], also for FAIL (the setup window is closed).
    fun key(answer: ByteArray): ByteArray? {
        if (answer.size != Keyx.LEN || answer[0].toInt() != Keyx.MSG) return null
        return Keyx.derive(pair.private as ECPrivateKey, pub, answer.copyOfRange(1, answer.size))
    }
}
