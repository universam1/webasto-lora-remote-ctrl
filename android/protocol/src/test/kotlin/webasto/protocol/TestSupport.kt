package webasto.protocol

import java.io.File
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

// Shared vectors of the PWA tests; a missing file fails the tests.
object Vectors {
    val file = File("../../pwa/test/vectors.json")

    @Suppress("UNCHECKED_CAST")
    val root: Map<String, Any?> by lazy {
        require(file.isFile) { "missing ${file.absolutePath}" }
        Json(file.readText()).value() as Map<String, Any?>
    }
}

// Minimal JSON reader: objects, arrays, strings, integers and doubles (as Long or Double), booleans, null.
class Json(private val s: String) {
    private var i = 0

    fun value(): Any? {
        ws()
        val v = when (val c = s[i]) {
            '{' -> obj()
            '[' -> arr()
            '"' -> str()
            't' -> lit("true", true)
            'f' -> lit("false", false)
            'n' -> lit("null", null)
            else -> if (c == '-' || c.isDigit()) num() else error("bad json at $i")
        }
        return v
    }

    private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
    private fun lit(w: String, v: Any?): Any? { check(s.startsWith(w, i)); i += w.length; return v }

    private fun obj(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        i++; ws()
        if (s[i] == '}') { i++; return m }
        while (true) {
            ws(); val k = str(); ws(); check(s[i++] == ':')
            m[k] = value(); ws()
            when (s[i++]) { ',' -> continue; '}' -> return m; else -> error("bad object at $i") }
        }
    }

    private fun arr(): List<Any?> {
        val l = ArrayList<Any?>()
        i++; ws()
        if (s[i] == ']') { i++; return l }
        while (true) {
            l.add(value()); ws()
            when (s[i++]) { ',' -> continue; ']' -> return l; else -> error("bad array at $i") }
        }
    }

    private fun str(): String {
        check(s[i++] == '"')
        val sb = StringBuilder()
        while (s[i] != '"') {
            var c = s[i++]
            if (c == '\\') {
                c = s[i++]
                when (c) {
                    'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                    'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                    else -> sb.append(c)
                }
            } else sb.append(c)
        }
        i++
        return sb.toString()
    }

    private fun num(): Any {
        val st = i
        while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
        val t = s.substring(st, i)
        return t.toLongOrNull() ?: t.toDouble()
    }
}

// Server end written directly on javax.crypto from docs/ble-pwa.md, independent of Session and Handshake.
class TestServer(private val k: ByteArray, private val sn: ByteArray) {
    private var cn = ByteArray(0)
    var sk = ByteArray(0)
    private var tx = 0L
    private var rx = 0L

    private fun lab(l: String) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(k, "HmacSHA256")); doFinal(l.toByteArray() + cn + sn)
    }

    fun challenge(hello: ByteArray): ByteArray {
        check(hello.size == 17 && hello[0].toInt() == 1)
        cn = hello.copyOfRange(1, 17)
        return byteArrayOf(2) + sn + lab("WBS2").copyOf(16)
    }

    fun verify(proof: ByteArray): Boolean {
        if (proof.size != 17 || proof[0].toInt() != 3) return false
        if (!lab("WBC2").copyOf(16).contentEquals(proof.copyOfRange(1, 17))) return false
        sk = lab("WBK2").copyOf(16)
        return true
    }

    private fun iv(dir: Int, ctr: Long) = ByteArray(12).also {
        it[0] = dir.toByte()
        for (n in 0 until 4) it[8 + n] = (ctr shr (8 * n)).toByte()
    }

    private fun gcm(mode: Int, dir: Int, ctr: Long, chr: Int) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(sk, "AES"), GCMParameterSpec(128, iv(dir, ctr)))
        updateAAD(byteArrayOf(chr.toByte()))
    }

    fun useKey(sessionKey: ByteArray) { sk = sessionKey }

    fun seal(chr: Int, pt: ByteArray): ByteArray = sealWithCounter(chr, pt, ++tx)

    fun sealWithCounter(chr: Int, pt: ByteArray, ctr: Long): ByteArray {
        return ByteArray(4) { (ctr shr (8 * it)).toByte() } + gcm(Cipher.ENCRYPT_MODE, 0x53, ctr, chr).doFinal(pt)
    }

    fun open(chr: Int, f: ByteArray): ByteArray? {
        var ctr = 0L
        for (n in 0 until 4) ctr = ctr or ((f[n].toLong() and 0xFF) shl (8 * n))
        if (ctr <= rx) return null
        return try {
            gcm(Cipher.DECRYPT_MODE, 0x43, ctr, chr).doFinal(f, 4, f.size - 4).also { rx = ctr }
        } catch (e: java.security.GeneralSecurityException) { null }
    }

    // OK: 04 + sealed Info (AAD 2)
    fun ok(role: Int, transport: Int, fw: String) =
        byteArrayOf(4) + seal(2, byteArrayOf(1, role.toByte(), transport.toByte()) + fw.toByteArray())
}
