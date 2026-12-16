package dev.webasto.app

import android.content.Context
import java.io.File
import webasto.protocol.Proto
import webasto.protocol.deriveLoraKey

// The LoRa key (16 bytes) derived from the passphrase, sealed like K (Keystore AES-GCM, noBackupFilesDir). The setup
// sends it to a device together with K, as the PWA does. The passphrase itself is not stored.
class LoraKeyStore(private val file: SealedFile) {
    fun exists(): Boolean = file.exists()

    fun save(key: ByteArray) {
        require(key.size == Proto.LORA_KEY_LEN) { "LoRa key: ${Proto.LORA_KEY_LEN} bytes" }
        file.save(key)
    }

    // Derives the key (600000 iterations, so not on the main thread) and stores it; the arrays are wiped.
    fun savePassphrase(passphrase: String) {
        val k = deriveLoraKey(passphrase)
        try { save(k) } finally { k.fill(0) }
    }

    fun load(): ByteArray? = file.load()?.takeIf { it.size == Proto.LORA_KEY_LEN }

    fun delete() = file.delete()

    companion object {
        private const val ALIAS = "webasto-lora-k"

        fun forApp(dir: File) = LoraKeyStore(SealedFile(File(dir, "lora.key")) { keystoreAesKey(ALIAS) })
        fun of(ctx: Context) = forApp(ctx.applicationContext.noBackupFilesDir)
    }
}
