package dev.webasto.app

import java.io.File
import javax.crypto.spec.SecretKeySpec
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import webasto.protocol.deriveLoraKey

// Every message of the flows has a text in both languages with the right number of arguments.
class SettingsMessagesTest {
    private val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }

    private fun load(dir: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(res, "$dir/strings_settings.xml"))
        val list = doc.getElementsByTagName("string")
        return (0 until list.length).map { list.item(it) }.associate { it.attributes.getNamedItem("name").nodeValue to it.textContent }
    }

    private fun nameOf(id: Int): String =
        R.string::class.java.fields.first { it.getInt(null) == id }.name

    private fun argc(s: String) = Regex("%(\\d+)\\$[sd]").findAll(s).map { it.groupValues[1] }.toSet().size

    @Test
    fun everyMessageHasATextWithTheRightArguments() {
        val de = load("values")
        val en = load("values-en")
        for (m in Msg.entries) {
            val name = nameOf(m.id)
            assertNotNull(de[name], "no German text for $m")
            assertNotNull(en[name], "no English text for $m")
            assertEquals(m.argc, argc(de.getValue(name)), "German arguments of $m")
            assertEquals(m.argc, argc(en.getValue(name)), "English arguments of $m")
        }
    }

    @Test
    fun noDashesInTheTexts() {
        for (dir in listOf("values", "values-en")) for ((k, v) in load(dir)) {
            assertFalse(v.contains('–') || v.contains('—'), "$dir $k")
        }
    }

    @Test
    fun languageFollowsTheFirstTagOfTheList() {
        assertEquals(AppLanguage.System, AppLanguage.of(""))
        assertEquals(AppLanguage.System, AppLanguage.of(null))
        assertEquals(AppLanguage.German, AppLanguage.of("de"))
        assertEquals(AppLanguage.German, AppLanguage.of("de-DE,en-US"))
        assertEquals(AppLanguage.English, AppLanguage.of("en-GB"))
        assertEquals(AppLanguage.System, AppLanguage.of("fr"))
        assertEquals(AppLanguage.System, AppLanguage.of("deu"))
    }

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun loraKeyIsSealedAndRoundTrips() {
        val wrap = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val f = File(tmp.root, "lora.key")
        val store = LoraKeyStore(SealedFile(f) { wrap })
        assertFalse(store.exists())
        assertNull(store.load())
        val k = ByteArray(16) { (it * 3).toByte() }
        store.save(k)
        assertTrue(store.exists())
        assertContentEquals(k, store.load())
        assertFalse(f.readBytes().toList().windowed(16).any { it == k.toList() })
        store.delete()
        assertFalse(store.exists())
    }

    @Test
    fun savedPassphraseGivesTheLoraKeyOfTheProtocol() {
        val wrap = SecretKeySpec(ByteArray(32) { (it + 5).toByte() }, "AES")
        val store = LoraKeyStore(SealedFile(File(tmp.root, "l2.key")) { wrap })
        store.savePassphrase("a passphrase of 12+")
        assertContentEquals(deriveLoraKey("a passphrase of 12+"), store.load())
    }
}
