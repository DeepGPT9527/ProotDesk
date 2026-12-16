package dev.prootdesk

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.Serializable
import org.junit.Assert.*
import org.junit.Test

class UiRecoveryTest {
    private fun restored(value: Serializable): Any {
        val data = ByteArrayOutputStream().also { stream -> ObjectOutputStream(stream).use { it.writeObject(value) } }
        return ObjectInputStream(ByteArrayInputStream(data.toByteArray())).use { it.readObject() }
    }

    @Test fun documentPickerRequestsKeepOriginalDestinationsAndOptions() {
        val requests = listOf(
            ImageImportSubmission("  example:tag  ", 5), ImageExportRequest("image-a", "oci"),
            MappingFileRequest("db/cache", "db/cache", 7), BrowserImport("/tmp/example", true),
        )
        requests.forEach { assertEquals(it, restored(it)) }
        assertNull(ImageImportSubmission(" ", 1).reference)
        assertEquals("example:tag", (restored(requests.first()) as ImageImportSubmission).reference)
    }

    @Test fun unsavedFileEditsKeepOriginalHashAndPromptOnlyForEditableText() {
        val draft = FileEditDraft("session-a")
        assertFalse(draft.dirty())
        draft.original.value = FileReadResult("", "old", 3, "hash", false)
        draft.text.value = "new"
        assertTrue(draft.dirty())
        assertEquals("hash", draft.original.value?.sha256)
        draft.text.value = "old"
        assertFalse(draft.dirty())
        draft.original.value = FileReadResult("", "partial", 900000, "hash", true)
        assertFalse(draft.dirty())
    }

    @Test fun configExitProtectsBothFieldAndMountChanges() {
        val draft = ConfigurationDraft("session-b")
        draft.seed.value = EditorSeed(ImageDefaults(), "", "", "", "", "", emptyList(), emptyList())
        assertFalse(draft.dirty())
        draft.env.value = "A=1"
        assertTrue(draft.dirty())
        draft.env.value = ""
        draft.mounts.value = listOf(EditorMountRow(0, MountRequest("/db")))
        assertTrue(draft.dirty())
        draft.mounts.value = emptyList()
        assertFalse(draft.dirty())
    }

    @Test fun executionResultsStayWithTheirContainerAndRequest() {
        val first = ContainerExecState("A")
        val second = ContainerExecState("B")
        first.command = "draft-A"
        val token = first.begin()!!
        assertNull(first.begin())
        val other = second.begin()!!
        first.finish(token, "result-A")
        assertNotEquals(first.command, second.command)
        assertTrue(second.executing)
        assertEquals("", second.output)
        second.finish(other, "result-B")
        val current = first.begin()!!
        first.finish(token, "late-A")
        assertTrue(first.executing)
        first.finish(current, "current-A")
        assertEquals("current-A", first.output)
        assertEquals("result-B", second.output)
        assertNull(ContainerExecState(null).begin())
    }

    @Test fun enterSubmitsDraftAndControlKeysRemainDirect() {
        assertEquals(TerminalShortcut.SUBMIT, terminalShortcut("\r", "echo ok"))
        assertEquals(TerminalShortcut.CONTROL, terminalShortcut("\r", ""))
        assertEquals(TerminalShortcut.CONTROL, terminalShortcut("\u0003", "echo ok"))
        assertEquals(TerminalShortcut.CONTROL, terminalShortcut("\u001b[A", "echo ok"))
        for (symbol in listOf("|", "/", "-", "~")) {
            assertEquals(TerminalShortcut.INSERT, terminalShortcut(symbol, ""))
            val inserted = insertTerminalSymbol(TextFieldValue("abc", TextRange(2, 1)), symbol)
            assertEquals("a${symbol}c", inserted.text)
            assertEquals(TextRange(2), inserted.selection)
        }
    }

}
