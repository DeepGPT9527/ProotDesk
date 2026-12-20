package dev.prootdesk

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MetadataCommitTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun interruptedWriteKeepsCommittedConfigurationAndRetryReplacesOnlyTheStage() {
        val target = temp.newFile("settings.json")
        val stage = File(temp.root, "settings.json.tmp")
        val saved = JSONObject().put("port", 9108)
        atomicJson(target, saved)
        stage.writeText("{")
        assertEquals(9108, JSONObject(target.readText()).getInt("port"))
        atomicJson(target, JSONObject().put("port", 9000))
        assertEquals(9000, JSONObject(target.readText()).getInt("port"))
        assertFalse(stage.exists())
    }

    @Test fun refusesUnexpectedTemporaryLinkAndPreservesBothFiles() {
        val target = temp.newFile("settings.json").apply { writeText("prior") }
        val other = temp.newFile("unrelated").apply { writeText("keep") }
        Files.createSymbolicLink(File(temp.root, "settings.json.tmp").toPath(), other.toPath())
        assertTrue(runCatching { atomicJson(target, JSONObject()) }.isFailure)
        assertEquals("prior", target.readText())
        assertEquals("keep", other.readText())
    }
}
