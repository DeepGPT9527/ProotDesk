package dev.prootdesk

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class LicenseScreenTest {
    private val assets = File("src/main/assets")

    @Test fun everyBundledNoticeCanBeOpenedFromSettings() {
        val documents = licenseGroups.flatMap { it.second }.map { it.path }
        assertEquals(documents.size, documents.distinct().size)
        val files = listOf("licenses", "terminal").flatMap { folder ->
            File(assets, folder).listFiles().orEmpty().filter { it.extension == "txt" }
                .map { "$folder/${it.name}" }
        }
        assertEquals(files.toSet(), documents.toSet())
        documents.forEach { path -> assertTrue(path, File(assets, path).readText().isNotBlank()) }
    }

    @Test fun licenseAssetsMatchSourceAndIncludeRuntimeNotices() {
        fun text(name: String) = File(assets, "licenses/$name.txt").readText()
        assertEquals(File("../../LICENSE").readText(), text("LICENSE-ProotDesk"))
        assertEquals(File("../../THIRD_PARTY_NOTICES.md").readText(), text("THIRD_PARTY_NOTICES"))
        assertTrue(text("android-runtime").contains("org.nanohttpd:nanohttpd:2.3.1   BSD-3-Clause"))
        assertTrue(text("LICENSE-NanoHTTPD").contains("2012 - 2016, nanohttpd"))
        assertTrue(text("LICENSE-talloc").contains("GNU LESSER GENERAL PUBLIC LICENSE"))
        assertTrue(text("COPYING-PRoot").contains("STMicroelectronics"))
        assertTrue(text("go-modules").contains("github.com/google/go-containerregistry"))
    }

    @Test fun localizedLicensePageHasMatchingKeys() {
        fun names(locale: String): Set<String> {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(File("src/main/res/$locale/oss_licenses.xml"))
            val strings = doc.getElementsByTagName("string")
            return (0 until strings.length).map { index ->
                val entry = strings.item(index) as Element
                assertTrue(entry.textContent.isNotBlank())
                entry.getAttribute("name")
            }.toSet()
        }
        assertEquals(names("values"), names("values-zh-rCN"))
    }
}
