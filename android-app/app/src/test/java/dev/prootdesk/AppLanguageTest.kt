package dev.prootdesk

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class AppLanguageTest {
    @Test fun systemIsTheDefaultAndExplicitOptionsRoundTrip() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag("fr-FR"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag("zh-Hant-TW"))
        AppLanguage.entries.forEach { assertEquals(it, AppLanguage.fromTag(it.tag)) }
        assertEquals(AppLanguage.CHINESE, AppLanguage.fromTag("zh-Hans-CN,en-US"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromTag("en-GB,zh-CN"))
    }
    @Test fun systemLanguagePickerAndInAppOptionsAgree() {
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val nodes = parser.parse(File("src/main/res/xml/app_locales.xml")).getElementsByTagName("locale")
        val tags = (0 until nodes.length).map { nodes.item(it).attributes.getNamedItem("android:name").nodeValue }
        assertEquals(AppLanguage.entries.map { it.tag }.filter { it.isNotEmpty() }.sorted(), tags.sorted())
        val app = parser.parse(File("src/main/AndroidManifest.xml")).getElementsByTagName("application").item(0)
        assertEquals("@xml/app_locales", app.attributes.getNamedItem("android:localeConfig").nodeValue)
    }
}
