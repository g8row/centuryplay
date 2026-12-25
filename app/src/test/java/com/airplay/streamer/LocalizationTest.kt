package com.airplay.streamer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LocalizationTest {
    private val res = File("src/main/res")
    private val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
    private val placeholder = Regex("""%(?:\d+\$)?(?:\.\d+)?[dsf]""")

    private fun strings(folder: String): Map<String, List<String>> {
        val nodes = parser.parse(res.resolve("$folder/strings.xml")).getElementsByTagName("string")
        return (0 until nodes.length).associate { i ->
            val node = nodes.item(i) as Element
            val key = node.getAttribute("name")
            assertTrue("$folder/$key is empty", node.textContent.isNotBlank())
            key to placeholder.findAll(node.textContent).map { it.value }.sorted().toList()
        }
    }

    @Test fun configuredTranslationsMatchDefaultStrings() {
        val defaults = strings("values")
        val nodes = parser.parse(res.resolve("xml/locales_config.xml")).getElementsByTagName("locale")
        val tags = (0 until nodes.length).map { (nodes.item(it) as Element).getAttribute("android:name") }
        assertEquals(tags.distinct(), tags)
        assertTrue("English is the default resource set", "en" in tags)
        for (tag in tags - "en") {
            val folder = when {
                '-' !in tag -> "values-$tag"
                res.resolve("values-" + tag.replace("-", "-r")).isDirectory -> "values-" + tag.replace("-", "-r")
                else -> "values-b+" + tag.replace('-', '+')
            }
            val translated = strings(folder)
            assertEquals(tag, defaults.keys, translated.keys)
            defaults.forEach { (key, args) -> assertEquals("$tag/$key", args, translated[key]) }
        }
    }
}
