package dev.prootdesk

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Persisted, non-resumable bookkeeping for Engine-owned asynchronous container creation. */
data class CreateTask(
    val id: String,
    val containerId: String,
    val imageId: String,
    val state: String,
    val stage: String,
    val message: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
) {
    internal fun json() = JSONObject()
        .put("id", id).put("containerId", containerId).put("imageId", imageId)
        .put("state", state).put("stage", stage).put("message", message)
        .put("createdAt", createdAt).put("updatedAt", updatedAt)
}

/**
 * Stores only opaque IDs and generic task status. Callers must never put command, environment,
 * mount contents, credentials, or raw exception text into [CreateTask.message].
 * Pending work is marked interrupted after process restart and is never replayed automatically.
 */
class CreateTaskStore(
    home: File,
    private val removeEvictedFile: (File) -> Unit = { Files.delete(it.toPath()) },
    private val persist: (File, JSONObject) -> Unit = ::atomicWrite,
) {
    private val root = File(home, "create-tasks").apply { mkdirs() }
    // The bounded list is a presentation window. Recovery and ID lookups need every retained row.
    private val records = load().associateByTo(mutableMapOf()) { it.id }
    private val mutableTasks = MutableStateFlow(visibleTasks())
    val tasks: StateFlow<List<CreateTask>> get() = mutableTasks

    private fun file(id: String): File {
        require(validId(id)) { "Invalid create task ID" }
        return File(root, "$id.json")
    }

    @Synchronized
    fun enqueue(id: String, containerId: String, imageId: String): CreateTask {
        file(id); file(containerId); file(imageId)
        require(id !in records && !file(id).exists()) { "Create task already exists" }
        val now = System.currentTimeMillis()
        val createdAt = maxOf(now, (records.values.maxOfOrNull { it.createdAt } ?: 0L) + 1L)
        val task = CreateTask(id, containerId, imageId, QUEUED, WAITING_IMAGE_LOCK,
            "创建任务已排队", createdAt, now)
        val victim = if (records.size < MAX_TASKS) null else records.values
            .filter { it.state in EVICTABLE_STATES }
            .minWithOrNull(compareBy<CreateTask> { it.createdAt }.thenBy { it.id })
        check(records.values.count { it.state in PENDING_STATES } < MAX_TASKS) {
            "Create task history is full of active tasks"
        }
        // A backlog awaiting reconciliation may exceed the window. Never delete it to admit work.
        if (victim == null) commit(task) else enqueueByEvictingOldestTerminal(task, victim)
        return task
    }

    private fun enqueueByEvictingOldestTerminal(task: CreateTask, victim: CreateTask) {
        val oldFile = file(victim.id)
        val tombstone = File(root, ".${victim.id}-${java.util.UUID.randomUUID()}.evicted")
        moveAtomic(oldFile, tombstone, replace = false)
        val newFile = file(task.id)
        try {
            persist(newFile, task.json())
        } catch (failure: Exception) {
            runCatching { moveAtomic(tombstone, oldFile, replace = false) }
                .exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        try {
            removeEvictedFile(tombstone)
        } catch (failure: Exception) {
            runCatching { Files.deleteIfExists(newFile.toPath()) }
                .exceptionOrNull()?.let(failure::addSuppressed)
            runCatching { moveAtomic(tombstone, oldFile, replace = false) }
                .exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        records.remove(victim.id)
        publish(task)
    }

    private fun moveAtomic(source: File, target: File, replace: Boolean) {
        val options = if (replace) arrayOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            else arrayOf(StandardCopyOption.ATOMIC_MOVE)
        try {
            Files.move(source.toPath(), target.toPath(), *options)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            val fallback = if (replace) arrayOf(StandardCopyOption.REPLACE_EXISTING) else emptyArray()
            Files.move(source.toPath(), target.toPath(), *fallback)
        }
    }

    @Synchronized
    fun update(id: String, state: String, stage: String, message: String): CreateTask {
        val previous = get(id)
        check(previous.state != ARCHIVED) { "Archived create task cannot be updated" }
        require(state in STATES && state != ARCHIVED) { "Invalid create task state" }
        require(stage in STAGES) { "Invalid create task stage" }
        val next = previous.copy(state = state, stage = stage, message = message.take(MAX_MESSAGE),
            updatedAt = System.currentTimeMillis())
        commit(next)
        return next
    }

    /** Engine validates the filesystem and obtains local confirmation before archiving. */
    @Synchronized
    fun archive(id: String): CreateTask {
        val previous = get(id)
        check(previous.state in UNRESOLVED_STATES) { "Create task is not awaiting review" }
        val archived = previous.copy(
            state = ARCHIVED,
            message = "已手动核对并归档（${previous.state}）。仅更新任务记录。",
            updatedAt = System.currentTimeMillis(),
        )
        commit(archived)
        return archived
    }

    @Synchronized
    fun get(id: String): CreateTask {
        file(id)
        return getOrNull(id) ?: error("Create task not found")
    }

    @Synchronized
    fun getOrNull(id: String): CreateTask? {
        file(id)
        return records[id]
    }

    @Synchronized
    fun unresolvedTasks(): List<CreateTask> = records.values.filter {
        it.state in UNRESOLVED_STATES
    }.sortedWith(NEWEST_FIRST)

    private fun visibleTasks(): List<CreateTask> {
        val sorted = records.values.sortedWith(NEWEST_FIRST)
        if (sorted.size <= MAX_TASKS) return sorted
        // Active workers must remain visible even after a clock change or a legacy overflow.
        val (active, history) = sorted.partition { it.state in PENDING_STATES }
        return (active + history.take((MAX_TASKS - active.size).coerceAtLeast(0))).sortedWith(NEWEST_FIRST)
    }

    private fun commit(task: CreateTask) {
        val target = file(task.id)
        persist(target, task.json())
        publish(task)
    }

    private fun publish(task: CreateTask) {
        records[task.id] = task
        mutableTasks.value = visibleTasks()
    }

    private fun load(): List<CreateTask> {
        return root.listFiles().orEmpty()
            .filter { it.isFile && it.extension == "json" }
            .mapNotNull { diskFile ->
                runCatching {
                    val json = JSONObject(diskFile.readText())
                    val id = json.getString("id")
                    require(validId(id) && diskFile.name == "$id.json")
                    val containerId = json.getString("containerId")
                    val imageId = json.getString("imageId")
                    require(validId(containerId) && validId(imageId))
                    val originalState = json.getString("state")
                    require(originalState in STATES)
                    val originalStage = json.getString("stage")
                    require(originalStage in STAGES)
                    val createdAt = json.optLong("createdAt", 0L)
                    val updatedAt = json.optLong("updatedAt", createdAt)
                    val interrupted = originalState in PENDING_STATES
                    CreateTask(id, containerId, imageId,
                        if (interrupted) INTERRUPTED else originalState,
                        originalStage,
                        if (interrupted) INTERRUPTED_MESSAGE else json.optString("message").take(MAX_MESSAGE),
                        createdAt, updatedAt).let { task ->
                        if (interrupted) runCatching { persist(file(id), task.json()) }
                        task
                    }
                }.getOrNull()
            }
    }

    private fun validId(value: String) = value.matches(ID_PATTERN)

    companion object {
        const val MAX_TASKS = 100
        const val MAX_MESSAGE = 2048
        const val QUEUED = "QUEUED"
        const val RUNNING = "RUNNING"
        const val CANCELLING = "CANCELLING"
        const val SUCCEEDED = "SUCCEEDED"
        const val FAILED = "FAILED"
        const val CANCELLED = "CANCELLED"
        const val INTERRUPTED = "INTERRUPTED"
        const val ARCHIVED = "ARCHIVED"
        const val CLEANUP_PENDING = "CLEANUP_PENDING"
        const val WAITING_IMAGE_LOCK = "waiting-image-lock"
        const val CLONE = "clone"
        const val MOUNT_INITIALIZATION = "mount-initialization"
        const val COMMITTED = "committed"
        const val INTERRUPTED_MESSAGE = "App终止时创建结果待核对；请检查容器列表，不会自动重跑或删除容器"
        private val NEWEST_FIRST = compareByDescending<CreateTask> { it.createdAt }.thenBy { it.id }
        private val ID_PATTERN = Regex("[A-Za-z0-9-]{1,64}")
        private val PENDING_STATES = setOf(QUEUED, RUNNING, CANCELLING)
        private val UNRESOLVED_STATES = setOf(INTERRUPTED, CLEANUP_PENDING)
        private val EVICTABLE_STATES = setOf(SUCCEEDED, FAILED, CANCELLED, ARCHIVED)
        private val STATES = PENDING_STATES + UNRESOLVED_STATES + EVICTABLE_STATES
        private val STAGES = setOf(WAITING_IMAGE_LOCK, CLONE, MOUNT_INITIALIZATION, COMMITTED,
            "cancelled", "cleanup-pending", "failed")

        private fun atomicWrite(file: File, json: JSONObject) {
            val tmpPath = Files.createTempFile(requireNotNull(file.parentFile).toPath(), ".${file.name}-", ".tmp")
            try {
                java.io.FileOutputStream(tmpPath.toFile()).use { output ->
                    output.write(json.toString(2).toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
                try {
                    Files.move(tmpPath, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(tmpPath, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(tmpPath)
            }
        }
    }
}
