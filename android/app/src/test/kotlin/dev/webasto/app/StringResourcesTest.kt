package dev.webasto.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Every German string needs an English one, with the same format arguments.
class StringResourcesTest {
    private val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
    private val names = listOf("shell", "overview", "climate", "history", "settings", "ota", "home", "appupdate", "nclogin").map { "strings_$it.xml" }

    private fun load(dir: String, file: String): Map<String, String> {
        val f = File(res, "$dir/$file")
        assertTrue(f.isFile, "missing $f")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f)
        val list = doc.getElementsByTagName("string")
        return (0 until list.length).map { list.item(it) }
            .filter { it.attributes.getNamedItem("translatable")?.nodeValue != "false" }
            .associate { it.attributes.getNamedItem("name").nodeValue to it.textContent }
    }

    private fun args(s: String) = Regex("%\\d+\\$[sd]").findAll(s).map { it.value }.sorted().toList()

    @Test
    fun everyGermanStringHasAnEnglishOne() {
        for (n in names) {
            val de = load("values", n)
            val en = load("values-en", n)
            assertTrue(de.isNotEmpty(), "$n is empty")
            assertEquals(de.keys, en.keys, "keys differ in $n")
        }
    }

    @Test
    fun formatArgumentsMatch() {
        for (n in names) {
            val de = load("values", n)
            val en = load("values-en", n)
            for ((k, v) in de) assertEquals(args(v), args(en[k].orEmpty()), "$n: $k")
        }
    }

    @Test
    fun noDuplicateNamesAcrossFiles() {
        val all = names.flatMap { load("values", it).keys }
        assertEquals(all.size, all.toSet().size)
    }
}
