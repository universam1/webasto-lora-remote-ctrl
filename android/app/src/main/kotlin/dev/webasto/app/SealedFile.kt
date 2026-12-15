package dev.webasto.app

import java.io.File
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Small secrets of any length, sealed like KeyFile: [version u8 = 1][ivLen u8][iv][ciphertext + 16 byte tag].
class SealedFile(private val file: File, private val secretKey: () -> SecretKey) {
    fun exists(): Boolean = file.isFile

    fun save(data: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secretKey()) }
        val iv = cipher.iv
        val bytes = byteArrayOf(VERSION, iv.size.toByte()) + iv + cipher.doFinal(data)
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(bytes)
        check(tmp.renameTo(file)) { "cannot replace ${file.name}" }
    }

    // Null when there is no file, the format is unknown, the wrapping key is gone or the file was changed.
    fun load(): ByteArray? {
        try {
            val b = file.readBytes()
            if (b.size < 2 || b[0] != VERSION) return null
            val ivLen = b[1].toInt() and 0xFF
            if (ivLen < 12 || b.size < 2 + ivLen + TAG_LEN) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_LEN * 8, b, 2, ivLen))
            return cipher.doFinal(b, 2 + ivLen, b.size - 2 - ivLen)
        } catch (e: Exception) {
            return null
        }
    }

    fun delete() {
        file.delete()
    }

    companion object {
        const val VERSION: Byte = 1
        private const val TAG_LEN = 16
        private const val ALIAS = "webasto-uplink"

        fun forUplink(dir: File): SealedFile = SealedFile(File(dir, "uplink.cfg")) { keystoreAesKey(ALIAS) }
    }
}
