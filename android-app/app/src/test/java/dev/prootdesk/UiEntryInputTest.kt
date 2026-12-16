package dev.prootdesk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UiEntryInputTest {
    @Test fun terminalEntryUsesThreeExplicitShellPaths() {
        assertEquals(listOf("/bin/sh", "/bin/bash", "/bin/ash"), TerminalShell.presets)
        assertEquals("/opt/shell", TerminalShell.resolve("/bin/sh", true, "/opt/shell"))
    }
    @Test fun terminalEntryRejectsMultilineTextBeforeSend() {
        assertTrue(runCatching { TerminalTextInput.validate("one\ntwo") }.isFailure)
        TerminalTextInput.validate("echo one")
    }
    @Test fun browserPathsAreLogicalGuestPaths() {
        assertEquals("/app/config.txt", ContainerFileUiInput.path("config.txt", "/app"))
        assertEquals("/etc/app.conf", ContainerFileUiInput.path(" /etc/./app.conf ", "/app"))
        assertEquals("/", ContainerFileUiInput.parent("/app"))
        assertEquals("/app", ContainerFileUiInput.parent("/app/config.txt"))
    }
    @Test fun browserTraversalAndInvalidInputAreRejected() {
        listOf("", "../host", "sub/../host", "a\\b", "a\u0000b").forEach { value ->
            try { ContainerFileUiInput.path(value); fail("Expected rejection") } catch (_: IllegalArgumentException) { }
        }
    }
}
