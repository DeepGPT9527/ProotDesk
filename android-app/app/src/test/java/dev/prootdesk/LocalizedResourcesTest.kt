package dev.prootdesk

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

/** Check translated templates without booting Android or using dependency resources. */
class LocalizedResourcesTest {
    private val res = File("src/main/res")
    private val placeholder = Regex("""%[0-9]+\$[ds]""")
    private fun templates(file: File): Map<String, List<String>> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.documentElement.childNodes
        val result = mutableMapOf<String, List<String>>()
        for (i in 0 until nodes.length) {
            val node = nodes.item(i) as? Element ?: continue
            val key = node.tagName + "/" + node.getAttribute("name")
            val entries = if (node.tagName == "plurals") {
                val items = node.getElementsByTagName("item")
                val variants = (0 until items.length).map { items.item(it) as Element }
                val categories = variants.map { it.getAttribute("quantity") }
                assertTrue(key, "other" in categories)
                if (file.parentFile?.name == "values") assertTrue(key, "one" in categories)
                variants
            } else listOf(node)
            val signatures = entries.map { entry ->
                val text = entry.textContent
                assertTrue(key, text.isNotBlank())
                assertFalse(key, '%' in placeholder.replace(text, ""))
                placeholder.findAll(text).map { it.value }.sorted().toList()
            }.distinct()
            assertEquals(key, 1, signatures.size)
            assertNull(key, result.put(key, signatures.single()))
        }
        return result
    }

    @Test fun simplifiedChineseMatchesDefaultKeysAndFormatArguments() {
        for (name in listOf("terminal", "settings", "notification", "navigation_settings", "language", "home", "image_actions", "mcp_tools", "mcp_ui", "permission_controls", "page_help", "mapping_repair", "container_transfers", "file_errors", "diagnostics", "ui_recovery", "container_usage")) {
            val defaults = templates(File(res, "values/$name.xml"))
            assertTrue(name, defaults.isNotEmpty())
            assertEquals(name, defaults, templates(File(res, "values-zh-rCN/$name.xml")))
        }
    }
}
