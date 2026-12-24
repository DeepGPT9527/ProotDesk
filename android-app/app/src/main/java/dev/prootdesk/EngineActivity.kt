package dev.prootdesk

import android.content.Context
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow

internal enum class TaskLevel { INFO, WARN, ERROR }

/** Shared foreground accounting and logging for work that can outlive an Activity. */
internal class EngineActivity(
    private val context: Context,
    private val syncService: (Context) -> Unit,
) {
    val journal = JournalStore(context.filesDir)
    val taskLog = MutableStateFlow("")
    private val activeTasks = AtomicInteger()
    val count get() = activeTasks.get()

    fun begin() { activeTasks.incrementAndGet() }
    fun end() { activeTasks.decrementAndGet() }

    fun clientEvent(action: String, failed: Boolean = false) { journal.append(LogSource.CLIENT, action, if (failed) "ERROR" else "INFO") }
    fun task(line: String, source: LogSource = LogSource.ENGINE, scopeId: String? = null, level: TaskLevel = TaskLevel.INFO) {
        val safe = if (source == LogSource.PULL) PullTaskMessages.detail(line) else JournalStore.sanitize(line).take(8192)
        synchronized(taskLog) { taskLog.value = (taskLog.value + safe + "\n").takeLast(32768) }
        journal.append(source, safe, level.name, scopeId)
    }

    fun service(strict: Boolean = false) {
        try { syncService(context) } catch (e: Exception) {
            task("[service] ${e.message}", level = TaskLevel.WARN)
            if (strict) throw e
        }
    }

    suspend fun <T> transferActivity(action: suspend () -> T): T {
        begin()
        try { service(strict = true); return action() }
        finally { end(); service() }
    }
}
