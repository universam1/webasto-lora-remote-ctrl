package webasto.protocol

import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }

// PBKDF2-HMAC-SHA256 written out: the byte encoding of the password must not depend on the provider.
internal fun pbkdf2(password: ByteArray, salt: ByteArray, iterations: Int, len: Int): ByteArray {
    val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(password, "HmacSHA256")) }
    val out = ByteArray(len)
    var block = 1
    var off = 0
    while (off < len) {
        var u = mac.doFinal(salt + byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
        val t = u.copyOf()
        for (i in 1 until iterations) {
            u = mac.doFinal(u)
            for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
        }
        val n = minOf(t.size, len - off)
        t.copyInto(out, off, 0, n)
        off += n
        block++
    }
    return out
}

// K = PBKDF2-HMAC-SHA256(passphrase, "webasto-ble-v2", 20000, 32 bytes)
fun deriveKey(passphrase: String): ByteArray =
    pbkdf2(passphrase.toByteArray(Charsets.UTF_8), Proto.SALT.toByteArray(Charsets.US_ASCII), Proto.PBKDF2_ITER, Proto.KEY_LEN)

// Kp = PBKDF2-HMAC-SHA256(setup code, "webasto-prov-v1", 4000, 32 bytes). The code is the normalized 10 characters.
fun deriveProvKey(code: String): ByteArray =
    pbkdf2(code.toByteArray(Charsets.UTF_8), Proto.PROV_SALT.toByteArray(Charsets.US_ASCII), Proto.PROV_ITER, Proto.KEY_LEN)

// LoRa key = PBKDF2-HMAC-SHA256(passphrase, "webasto-lora-v1", 600000, 16 bytes). The device never derives it.
fun deriveLoraKey(passphrase: String): ByteArray =
    pbkdf2(passphrase.toByteArray(Charsets.UTF_8), Proto.LORA_SALT.toByteArray(Charsets.US_ASCII), Proto.LORA_ITER, Proto.LORA_KEY_LEN)

// A random passphrase of 24 characters from the 32 character alphabet without 0, 1, I, O: 120 bits.
fun randomPassphrase(random: java.security.SecureRandom = java.security.SecureRandom()): String {
    val rnd = ByteArray(Proto.PASSPHRASE_LEN).also { random.nextBytes(it) }
    return String(CharArray(rnd.size) { Proto.PASSPHRASE_ALPHABET[rnd[it].toInt() and 31] })
}

// HMAC(K, label || cn || sn)
internal fun label(k: ByteArray, label: String, cn: ByteArray, sn: ByteArray): ByteArray =
    hmacSha256(k, label.toByteArray(Charsets.US_ASCII) + cn + sn)

internal fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

private fun iv(dir: Int, ctr: Long): ByteArray {
    val b = ByteArray(12)
    b[0] = dir.toByte()
    for (i in 0 until 4) b[8 + i] = (ctr ushr (8 * i)).toByte()
    return b
}

internal fun acceptCounter(last: Long, ctr: Long): Boolean = ctr != 0L && ctr > last

// One end of an authenticated connection. Counters are per direction, shared by all characteristics.
// The default directions are the client's: it sends TO_SERVER and receives TO_CLIENT.
class Session(
    sk: ByteArray,
    private val sendDir: Int = Proto.TO_SERVER,
    private val recvDir: Int = Proto.TO_CLIENT,
) {
    private val key = SecretKeySpec(sk, "AES")
    private var txCtr = 0L
    private var rxCtr = 0L

    private fun cipher(mode: Int, dir: Int, ctr: Long, chr: Int) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(Proto.TAG_LEN * 8, iv(dir, ctr)))
            updateAAD(byteArrayOf(chr.toByte()))
        }

    // [ctr u32 LE][ciphertext][tag 16]
    fun seal(chr: Int, plaintext: ByteArray): ByteArray {
        check(txCtr < 0xFFFFFFFFL) { "counter exhausted, reconnect" }
        val ctr = ++txCtr
        val head = ByteArray(Proto.CTR_LEN) { (ctr ushr (8 * it)).toByte() }
        return head + cipher(Cipher.ENCRYPT_MODE, sendDir, ctr, chr).doFinal(plaintext)
    }

    // Plaintext, or null for a short frame, a replayed or old counter, a wrong characteristic or a bad tag.
    // A rejected frame does not move the counter.
    fun open(chr: Int, frame: ByteArray): ByteArray? {
        if (frame.size < Proto.OVERHEAD) return null
        var ctr = 0L
        for (i in 0 until 4) ctr = ctr or ((frame[i].toLong() and 0xFF) shl (8 * i))
        if (!acceptCounter(rxCtr, ctr)) return null
        val pt = try {
            cipher(Cipher.DECRYPT_MODE, recvDir, ctr, chr).doFinal(frame, Proto.CTR_LEN, frame.size - Proto.CTR_LEN)
        } catch (e: GeneralSecurityException) {
            return null
        }
        rxCtr = ctr
        return pt
    }
}
