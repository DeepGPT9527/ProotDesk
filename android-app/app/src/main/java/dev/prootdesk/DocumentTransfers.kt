package dev.prootdesk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface DocumentTransfer {
    class Running(val task: ContainerTransferTask, val job: Job) : DocumentTransfer
    class Finished(val restoring: Boolean, val containerId: String? = null,
        val failureHint: Int? = null, val cancelled: Boolean = false, val cloned: Boolean = false) : DocumentTransfer
}

// One transfer per engine. Only the URI and immutable request parameters cross
// the Activity boundary. Never replay a provider write after process death.
internal class DocumentTransfers(
    private val scope: CoroutineScope,
    private val onChange: () -> Unit,
    private val record: (String) -> Unit,
) {
    private val current = MutableStateFlow<DocumentTransfer?>(null)
    val state = current.asStateFlow()
    private var closed = false

    @Synchronized
    fun start(restoring: Boolean, cloned: Boolean = false, action: suspend (ContainerTransferTask) -> String?): Boolean {
        if (closed || current.value != null) return false
        lateinit var task: ContainerTransferTask
        var outcome: DocumentTransfer.Finished? = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                outcome = DocumentTransfer.Finished(restoring, containerId = action(task), cloned = cloned)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val hint = when (e) {
                    is RestoreNameConflict -> R.string.restore_duplicate_name
                    is BackupConflict -> if (cloned) R.string.clone_stop else R.string.transfer_shared
                    is ArchiveSizeExceeded -> R.string.transfer_limit
                    else -> when (val category = fileErrorHint(e)) {
                        R.string.files_space, R.string.files_denied,
                        R.string.mapping_unavailable -> category
                        else -> when {
                            cloned -> R.string.clone_failed
                            restoring -> R.string.restore_failed
                            else -> R.string.backup_failed
                        }
                    }
                }
                outcome = DocumentTransfer.Finished(restoring, failureHint = hint, cloned = cloned)
                runCatching { record("document transfer failed (${task.progress.value.stage}, ${e.javaClass.simpleName})") }
            }
        }
        task = ContainerTransferTask(job, if (restoring && !cloned) "read" else "pack")
        val running = DocumentTransfer.Running(task, job)
        current.value = running
        job.invokeOnCompletion {
            current.compareAndSet(running, outcome ?: DocumentTransfer.Finished(restoring, cancelled = true, cloned = cloned))
            runCatching { onChange() }
        }
        job.start()
        return true
    }

    fun consume(result: DocumentTransfer.Finished) = current.compareAndSet(result, null)

    suspend fun shutdown() {
        val active = synchronized(this) {
            closed = true
            current.value as? DocumentTransfer.Running
        } ?: return
        active.task.requestCancel()
        check(withTimeoutOrNull(5000) { active.job.join(); true } == true) { "容器传输仍在收尾" }
    }
}
