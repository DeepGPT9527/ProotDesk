package dev.prootdesk

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class CrashRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    private fun failure() = IllegalStateException("secret-command TOKEN=secret-key /secret-path").apply {
        stackTrace = arrayOf(
            StackTraceElement("third.party.Library", "secret-method", "/secret-file", 5),
            StackTraceElement("dev.prootdesk.ConfigurationEditorKt", "secret-method", "/secret-file", 240)
        )
        initCause(IOException("secret-cause"))
        addSuppressed(IllegalArgumentException("secret-suppressed"))
    }

    @Test fun uncaughtFailureReachesSystemAndRestoresSafeReportAndJournalAfterRestart() {
        val home = temp.newFolder()
        val journal = JournalStore(home)
        val original = failure()
        val calls = mutableListOf<Pair<Thread, Throwable>>()
        val handler = UiCrashHandler(CrashRecovery(home), { thread, error -> calls.add(thread to error) }) {
            journal.append(LogSource.CLIENT, it, "ERROR")
        }

        handler.uncaughtException(Thread.currentThread(), original)

        assertEquals(listOf(Thread.currentThread() to original), calls)
        val report = CrashRecovery(home).pending.value!!
        assertEquals("UI crash IllegalStateException ConfigurationEditor:240", report.summary())
        val log = JournalStore(home).entries.value.single()
        assertEquals(LogSource.CLIENT, log.source)
        assertEquals("ERROR", log.level)
        assertEquals(report.summary(), log.message)
        assertFalse(File(home, "ui-crash.pending").readText().contains("secret"))
        assertFalse(File(home, "logs/engine-client.jsonl").readText().contains("secret"))
    }

    @Test fun dismissalSurvivesRestartAndIdenticalNewCrashPromptsAgain() {
        val home = temp.newFolder()
        val crash = UiCrash.capture(failure())
        CrashRecovery(home).record(crash)
        val firstLaunch = CrashRecovery(home)
        assertNotNull(firstLaunch.pending.value)
        assertTrue(firstLaunch.acknowledge())
        assertNull(firstLaunch.pending.value)
        assertTrue(firstLaunch.acknowledge())
        val nextLaunch = CrashRecovery(home)
        assertNull(nextLaunch.pending.value)
        assertEquals(crash.summary(), nextLaunch.latest?.summary())
        nextLaunch.record(crash)
        val afterCrash = CrashRecovery(home)
        assertEquals(crash.summary(), afterCrash.pending.value?.summary())
        assertTrue(afterCrash.acknowledge())
        assertNull(CrashRecovery(home).pending.value)
    }

    @Test fun newerCrashCannotBeAcknowledgedByOldPrompt() {
        val home = temp.newFolder()
        CrashRecovery(home).record(UiCrash.capture(failure()))
        val restored = CrashRecovery(home)
        restored.record(UiCrash.capture(SecurityException()))
        restored.acknowledge()
        assertEquals("SecurityException", CrashRecovery(home).pending.value?.type)
    }

    @Test fun brokenJournalDoesNotPreventRecordingOrForwarding() {
        val home = temp.newFolder()
        var forwarded: Throwable? = null
        val original = failure()
        UiCrashHandler(CrashRecovery(home), { _, error -> forwarded = error }) {
            throw IOException("log directory unavailable")
        }.uncaughtException(Thread.currentThread(), original)
        assertSame(original, forwarded)
        assertEquals(uiCrashSummary(original), CrashRecovery(home).pending.value?.summary())
    }

    @Test fun brokenMarkerDoesNotPreventLoggingOrForwarding() {
        val home = temp.newFolder()
        assertTrue(File(home, "ui-crash.pending").mkdir())
        val original = failure()
        val journal = JournalStore(home)
        var forwarded: Throwable? = null
        UiCrashHandler(CrashRecovery(home), { _, error -> forwarded = error }) {
            journal.append(LogSource.CLIENT, it, "ERROR")
        }.uncaughtException(Thread.currentThread(), original)
        assertSame(original, forwarded)
        assertNull(CrashRecovery(home).pending.value)
        assertEquals(uiCrashSummary(original), JournalStore(home).entries.value.single().message)
        assertTrue(home.listFiles()!!.none { it.name.startsWith(".ui-crash-") })
    }

    @Test fun failedDismissalIsReportedButStopsPromptingInThisProcess() {
        val home = temp.newFolder()
        CrashRecovery(home).record(UiCrash.capture(failure()))
        assertTrue(File(home, "ui-crash.reviewed").mkdir())
        val recovery = CrashRecovery(home)
        assertFalse(recovery.acknowledge())
        assertNull(recovery.pending.value)
        assertNotNull(CrashRecovery(home).pending.value)
    }

    @Test fun journalMessageAloneCannotCreateAPrompt() {
        val home = temp.newFolder()
        JournalStore(home).append(LogSource.CLIENT, "UI crash IOException Engine:7", "ERROR")
        val recovery = CrashRecovery(home)
        assertNull(recovery.latest)
        assertNull(recovery.pending.value)
    }

    @Test fun ignoresInvalidOversizedAndLinkedReports() {
        val home = temp.newFolder()
        val file = File(home, "ui-crash.pending")
        listOf(
            "{",
            """{"type":"secret"}""",
            """{"type":"IOException","component":"secret-path"}""",
            """{"type":"IOException","component":"Engine","line":-1}""",
            """{"type":"IOException","component":"Engine","line":"secret"}""",
            """{"type":"IOException","line":42}""",
            """{"type":"IOException"}""" + " ".repeat(512)
        ).forEach {
            file.writeText(it)
            assertNull(CrashRecovery(home).latest)
        }
        assertTrue(file.delete())
        val linked = temp.newFile().apply { writeText(UiCrash.capture(failure()).json().toString()) }
        Files.createSymbolicLink(file.toPath(), linked.toPath())
        assertNull(CrashRecovery(home).latest)
    }

    @Test fun sensitiveOrUnknownFrameNamesNeverEnterTheReport() {
        class SecretProblem : RuntimeException("secret")
        val error = SecretProblem().apply {
            stackTrace = arrayOf(
                StackTraceElement("dev.prootdesk.secret", "secret", "/secret-path", 1),
                StackTraceElement("dev.prootdesk.Engine\$secret", "secret", "/secret-path", -1)
            )
        }
        val report = UiCrash.capture(error)
        assertEquals("RuntimeException", report.type)
        assertEquals("Engine", report.component)
        assertNull(report.line)
        assertFalse(report.json().toString().contains("secret", ignoreCase = true))
    }

    @Test fun handlerDoesNotReadArbitraryExceptionTextOrReplaceOriginalFailure() {
        val home = temp.newFolder()
        val original = object : Exception() {
            override val message: String get() = throw IOException("secret")
        }.apply { stackTrace = emptyArray() }
        var calls = 0
        UiCrashHandler(CrashRecovery(home), { _, error -> assertSame(original, error); calls++ }) {
            throw AssertionError("reporting unavailable")
        }.uncaughtException(Thread.currentThread(), original)
        assertEquals(1, calls)
        assertEquals("UI crash Exception", CrashRecovery(home).pending.value?.summary())
    }

    @Test fun journalRetriesDirectoryCreationAfterStorageRecovers() {
        val home = temp.newFolder()
        val blocker = File(home, "logs").apply { writeText("offline") }
        val journal = JournalStore(home)
        journal.append(LogSource.CLIENT, "token=secret", "ERROR")
        assertFalse(journal.entries.value.single().message.contains("secret"))
        assertEquals("offline", blocker.readText())
        assertTrue(blocker.delete())
        journal.append(LogSource.CLIENT, "storage restored")
        assertEquals("storage restored", JournalStore(home).entries.value.single().message)
    }

    @Test fun journalRedactsQuotedAndHeaderCredentialsOnWriteAndLegacyRead() {
        val home = temp.newFolder()
        val journal = JournalStore(home)
        val raw = """denied --token "safe\" PRIVATE" password='two PRIVATE' Authorization: Basic PRIVATE """ +
            """{"api_key":"two PRIVATE"} https://name:PRIVATE@example.invalid Authorization=Bearer PRIVATE """ +
            """--secret "truncated PRIVATE"""
        val file = File(home, "logs/engine-client.jsonl")
        journal.append(LogSource.CLIENT, raw)
        assertFalse(file.readText().contains("PRIVATE"))
        val legacy = LogEntry(42L, "ERROR", LogSource.CLIENT, "fixture", raw)
        file.writeText(legacy.json().toString() + "\n")
        val restored = JournalStore(home).entries.value.single()
        assertFalse(restored.message.contains("PRIVATE"))
        assertTrue(restored.message.startsWith("denied"))
        assertEquals("fixture", restored.scope)
        assertEquals(42L, restored.at)
        assertEquals(restored.message, JournalStore.sanitize(restored.message))
    }
}
