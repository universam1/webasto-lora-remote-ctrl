package webasto.protocol

import java.security.SecureRandom

// Client side of the handshake on the Auth characteristic. Each step is a pure function of its inputs:
// hello(cn) -> send, proof(k, cn, CHALLENGE) -> send, accept(sk, OK) -> session.

class ProofResult(val message: ByteArray, val sk: ByteArray)

// Sealed Info frame. Unknown role or transport bytes are kept as they are (isReceiver and isSender are then both false).
class Info(val role: Int, val transport: Int, val fw: String, val version: Int = Proto.INFO_VERSION) {
    val isReceiver: Boolean get() = role == Role.RECEIVER
    val isSender: Boolean get() = role == Role.SENDER
    val roleName: String get() = ROLE_NAMES.getOrElse(role) { "?" }
    val transportName: String get() = TRANSPORT_NAMES.getOrElse(transport) { "?" }

    private companion object {
        val ROLE_NAMES = listOf("Receiver", "Sender", "Light")
        val TRANSPORT_NAMES = listOf("CAN", "W-BUS", "none")
    }
}

// The plain Info characteristic: one byte, the profile version. True only for the version this client speaks.
fun isCompatibleProfile(plainInfo: ByteArray): Boolean = plainInfo.isNotEmpty() && plainInfo[0].toInt() == Proto.PROFILE_VERSION

fun parseInfo(b: ByteArray): Info? = Handshake.parseInfo(b)

class Accepted(val session: Session, val info: Info)

object Handshake {
    fun randomNonce(): ByteArray = ByteArray(Proto.NONCE_LEN).also { SecureRandom().nextBytes(it) }

    // 01 cn[16]
    fun hello(cn: ByteArray): ByteArray {
        require(cn.size == Proto.NONCE_LEN)
        return byteArrayOf(Proto.HELLO.toByte()) + cn
    }

    // CHALLENGE is 02 sn[16] mac[16]. The server MAC is checked first; null means wrong passphrase or a fake unit.
    fun proof(k: ByteArray, cn: ByteArray, challenge: ByteArray): ProofResult? {
        if (challenge.size != 1 + Proto.NONCE_LEN + Proto.MAC_LEN || challenge[0].toInt() != Proto.CHALLENGE) return null
        val sn = challenge.copyOfRange(1, 1 + Proto.NONCE_LEN)
        val mac = challenge.copyOfRange(1 + Proto.NONCE_LEN, challenge.size)
        if (!constantTimeEquals(label(k, "WBS2", cn, sn).copyOf(Proto.MAC_LEN), mac)) return null
        val p = label(k, "WBC2", cn, sn).copyOf(Proto.MAC_LEN)
        val sk = label(k, "WBK2", cn, sn).copyOf(Proto.SK_LEN)
        return ProofResult(byteArrayOf(Proto.PROOF.toByte()) + p, sk)
    }

    // OK is 04 followed by the sealed Info frame (AAD 2). Null for FAIL or anything else.
    fun accept(sk: ByteArray, ok: ByteArray): Accepted? {
        if (ok.isEmpty() || ok[0].toInt() != Proto.OK) return null
        val session = Session(sk)
        val pt = session.open(Proto.CHR_INFO, ok.copyOfRange(1, ok.size)) ?: return null
        return Accepted(session, parseInfo(pt) ?: return null)
    }

    // [ver u8 = 1][role u8][transport u8][fw ASCII, NUL ends]
    fun parseInfo(b: ByteArray): Info? {
        if (b.size < 3 || b[0].toInt() != 1) return null
        val end = (3 until b.size).firstOrNull { b[it].toInt() == 0 } ?: b.size
        return Info(b[1].toInt() and 0xFF, b[2].toInt() and 0xFF, String(b, 3, end - 3, Charsets.US_ASCII))
    }
}
