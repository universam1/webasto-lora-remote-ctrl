package dev.webasto.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// The derived key K, sealed with AES-GCM. File: [version u8 = 1][ivLen u8][iv][ciphertext + 16 byte tag].
// The wrapping key comes from secretKey(); on the phone it lives in the Android Keystore and never leaves it.
class KeyFile(private val file: File, private val secretKey: () -> SecretKey) {
    fun exists(): Boolean = file.isFile

    fun save(k: ByteArray) {
        require(k.size == KEY_LEN) { "K must be $KEY_LEN bytes" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secretKey()) }
        val iv = cipher.iv
        val bytes = byteArrayOf(VERSION, iv.size.toByte()) + iv + cipher.doFinal(k)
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
            if (ivLen < 12 || b.size < 2 + ivLen + KEY_LEN + TAG_LEN) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_LEN * 8, b, 2, ivLen))
            return cipher.doFinal(b, 2 + ivLen, b.size - 2 - ivLen).takeIf { it.size == KEY_LEN }
        } catch (e: Exception) {
            return null
        }
    }

    fun delete() {
        file.delete()
    }

    companion object {
        const val VERSION: Byte = 1
        private const val KEY_LEN = 32
        private const val TAG_LEN = 16
        private const val ALIAS = "webasto-ble-k"

        fun forApp(dir: File): KeyFile = KeyFile(File(dir, "ble.key")) { keystoreKey() }

        // Generated on first use. No user authentication is required, so the service can open it in the background.
        private fun keystoreKey(): SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                .apply { init(spec) }.generateKey()
        }
    }
}
