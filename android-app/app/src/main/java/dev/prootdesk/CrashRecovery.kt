package dev.prootdesk

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Only fixed names and a source line may cross the crash-report boundary, including on reload. */
internal class UiCrash private constructor(val type: String, val component: String?, val line: Int?) {
    fun summary(): String = buildString {
        append("UI crash ").append(type)
        if (component != null) append(" ").append(component)
        if (line != null) append(":").append(line)
    }

    fun json(): JSONObject = JSONObject().put("type", type).apply {
        if (component != null) put("component", component)
        if (line != null) put("line", line)
    }

    companion object {
        private val types = setOf(
            "IllegalStateException", "IllegalArgumentException", "NullPointerException", "SecurityException",
            "IndexOutOfBoundsException", "ArrayIndexOutOfBoundsException", "ClassCastException",
            "ConcurrentModificationException", "UnsupportedOperationException", "ArithmeticException",
            "IllegalThreadStateException", "NumberFormatException", "NoSuchElementException", "IOException",
            "FileNotFoundException", "ActivityNotFoundException", "BadTokenException", "ResourcesNotFoundException",
            "RemoteServiceException", "ForegroundServiceDidNotStartInTimeException",
            "ForegroundServiceStartNotAllowedException", "TransactionTooLargeException",
            "OutOfMemoryError", "StackOverflowError", "AssertionError", "UnsatisfiedLinkError",
            "RuntimeException", "Exception", "Error", "Throwable"
        )
        private val components = setOf(
            "MainActivity", "Home", "Components", "ConfigurationEditor", "ContainerDeletion", "ContainerOpen",
            "ContainerService", "ContainerTransfers", "ContainerRestore", "RestoreReviewUi", "MappingRepairUi",
            "ContainerFileBrowser", "ContainerFiles", "FileContainerPage", "LogsPanel", "DiagnosticExport",
            "CrashRecoveryPrompt", "ContainerUsageDialog", "ContainerUsage", "RuntimeControls",
            "DocumentTransfers", "TransferIo", "McpSettingsEditor", "Engine", "SettingsScreen", "McpHost", "McpSettings", "MappingSettings",
            "NetworkSettings", "VolumeSettings", "PullCompletionPrompt", "PullTaskCard", "UpgradeTaskCard",
            "UpgradeUi", "TerminalUi", "NativeTerminalConnection", "BasicTerminalBuffer"
        )

        fun capture(error: Throwable): UiCrash {
            val name = error.javaClass.name.substringAfterLast('.').substringAfterLast('$')
            val type = name.takeIf { it in types } ?: when (error) {
                is RuntimeException -> "RuntimeException"
                is Exception -> "Exception"
                is Error -> "Error"
                else -> "Throwable"
            }
            // Throwable can supply a custom stack. Never copy arbitrary frame metadata or exception text.
            val trace = runCatching { error.stackTrace }.getOrNull()
            for (frame in trace.orEmpty().asSequence().take(128)) {
                if (!frame.className.startsWith("dev.prootdesk.")) continue
                val owner = frame.className.removePrefix("dev.prootdesk.").removePrefix("ui.")
                    .substringBefore('$').removeSuffix("Kt")
                if (owner in components) return UiCrash(type, owner, frame.lineNumber.takeIf { it in 1..999_999 })
            }
            return UiCrash(type, null, null)
        }

        fun decode(json: JSONObject): UiCrash {
            val type = json.getString("type")
            val component = if (json.has("component")) json.getString("component") else null
            val line = if (json.has("line")) json.get("line") as Int else null
            require(type in types && (component == null || component in components))
            require(line == null || (component != null && line in 1..999_999))
            return UiCrash(type, component, line)
        }
    }
}

internal fun uiCrashSummary(exception: Throwable): String = UiCrash.capture(exception).summary()

/** Keep the pending report independent of journal truncation, search filters and failed log writes. */
internal class CrashRecovery(private val home: File) {
    private val pendingFile = File(home, "ui-crash.pending")
    private val reviewedFile = File(home, "ui-crash.reviewed")
    private val awaitingReview = MutableStateFlow(read(pendingFile))
    val pending = awaitingReview.asStateFlow()
    val latest = pending.value ?: read(reviewedFile)

    private fun read(file: File): UiCrash? = try {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() !in 1..512L) null
        else UiCrash.decode(JSONObject(file.readText()))
    } catch (_: Exception) {
        null
    }

    // Called only from the uncaught handler. The next process will present the new report.
    @Synchronized fun record(crash: UiCrash) {
        val tmp = Files.createTempFile(home.toPath(), ".ui-crash-", ".tmp")
        try {
            FileOutputStream(tmp.toFile()).use {
                it.write(crash.json().toString().toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            Files.move(tmp, pendingFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            awaitingReview.value = null // A late dismissal must not acknowledge the next crash.
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /** Dismiss in memory even if the filesystem is unavailable. Warn that the notice may return. */
    @Synchronized fun acknowledge(): Boolean {
        if (awaitingReview.value == null) return true
        awaitingReview.value = null
        return try {
            Files.move(pendingFile.toPath(), reviewedFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            true
        } catch (_: Exception) {
            false
        }
    }
}

internal class UiCrashHandler(
    private val recovery: CrashRecovery,
    private val previous: Thread.UncaughtExceptionHandler,
    private val log: (String) -> Unit,
) : Thread.UncaughtExceptionHandler {
    constructor(engine: Engine, previous: Thread.UncaughtExceptionHandler) :
        this(engine.crashRecovery, previous, { engine.clientEvent(it, true) })

    override fun uncaughtException(thread: Thread, exception: Throwable) {
        try {
            // Best-effort diagnostics must never replace the original uncaught failure.
            runCatching {
                val crash = UiCrash.capture(exception)
                runCatching { recovery.record(crash) }
                log(crash.summary())
            }
        } finally {
            previous.uncaughtException(thread, exception)
        }
    }
}
