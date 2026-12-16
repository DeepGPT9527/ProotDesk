package dev.prootdesk

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Shared by persisted task snapshots, UI/MCP JSON and the Engine's pull diagnostics. */
internal object PullTaskMessages {
    fun detail(raw: String): String = JournalStore.sanitize(raw.replace(
        Regex("(?i)((?:password|passwd|token|secret|api[_-]?key|authorization)[\"']?\\s*[:=]\\s*)(?:\"[^\"]*\"|'[^']*')"), "$1[redacted]")
        .replace(Regex("(?i)(authorization(?:\\s*[:=]\\s*|\\s+))(?:basic|bearer)\\s+[^\\s,\"'}]+"), "$1[redacted]"))
        .replace(Regex("(?i)(--?(?:password|passwd|token|secret|api[_-]?key|authorization)(?:=|\\s+))(?:\"[^\"]*\"|'[^']*'|[^\\s]+)"), "$1[redacted]")
        .replace(Regex("\\s+"), " ").trim().take(2048)

    fun failure(raw: String, stage: String): String {
        val cause = detail(raw).removePrefix("Image operation failed:").trim()
            .removePrefix("error:").trim()
        val phase = detail(stage).take(80)
        val prefix = if (phase.isBlank() || phase in setOf("error", "failed")) "拉取失败" else "拉取失败（$phase）"
        if (cause.startsWith("could not parse reference:", ignoreCase = true))
            return "$prefix：镜像引用格式无效，请检查仓库名、标签或 digest。$cause".take(2048)
        val reason = if (cause.isBlank() || cause == "Image operation failed. See task log.")
            "核心未返回具体原因，请查看下载日志" else cause
        return "$prefix：$reason".take(2048)
    }
}

enum class PullState { RUNNING, FAILED, PAUSED, INTERRUPTED, DONE }
data class LayerProgress(val digest: String, val size: Long, val downloaded: Long, val state: String) {
    fun json() = JSONObject().put("digest", digest).put("size", size).put("downloaded", downloaded).put("state", state)
}
data class PullTask(val id: String, val reference: String, val state: PullState, val stage: String,
    val message: String, val layers: List<LayerProgress> = emptyList(), val imageDigest: String? = null,
    val updatedAt: Long = System.currentTimeMillis(), val createdAt: Long = updatedAt) {
    fun json() = JSONObject().put("id", id).put("reference", reference).put("state", state.name).put("stage", stage)
        .put("message", PullTaskMessages.detail(message)).put("imageDigest", imageDigest ?: "").put("updatedAt", updatedAt).put("createdAt", createdAt)
        .put("layers", JSONArray().apply { layers.forEach { put(it.json()) } })
    val totalBytes: Long get() = layers.fold(0L) { sum, layer -> sum + minOf(layer.size.coerceAtLeast(0), Long.MAX_VALUE - sum) }
    val downloadedBytes: Long get() = layers.fold(0L) { sum, layer -> sum + minOf(layer.downloaded.coerceAtLeast(0), Long.MAX_VALUE - sum) }
}

class PullTaskStore(home: File) {
    private val root = File(home, "pull-tasks").apply { mkdirs() }
    private val savedAt = mutableMapOf<String, Long>()
    val tasks = MutableStateFlow(load())
    private fun file(id: String): File { require(id.matches(Regex("[A-Za-z0-9-]{1,64}"))); return File(root, "$id.json") }
    private fun load(): List<PullTask> = root.listFiles().orEmpty().filter { it.isFile && it.extension == "json" }.mapNotNull { f ->
        runCatching {
            val j = JSONObject(f.readText()); val id = j.getString("id"); require(f == file(id))
            val original = PullState.valueOf(j.getString("state"))
            PullTask(id, j.getString("reference"), if (original == PullState.RUNNING) PullState.INTERRUPTED else original,
                j.optString("stage", "resolve"), if (original == PullState.RUNNING) "上次任务中断，可继续" else PullTaskMessages.detail(j.optString("message")),
                layers(j.optJSONArray("layers")), digest(j.optString("imageDigest")), j.optLong("updatedAt", 0),
                j.optLong("createdAt", j.optLong("updatedAt", 0)))
        }.getOrNull()
    }.sortedWith(compareByDescending<PullTask> { it.createdAt }.thenBy { it.id })
    private fun layers(a: JSONArray?): List<LayerProgress> {
        if (a == null) return emptyList()
        require(a.length() <= 4096) { "镜像层数量超出显示上限" }
        return (0 until a.length()).map { i ->
            val j = a.getJSONObject(i); val size = j.optLong("size", 0).coerceAtLeast(0)
            val raw = j.optLong("downloaded", 0).coerceAtLeast(0)
            LayerProgress(j.getString("digest"), size, raw, j.optString("state", "pending"))
        }
    }
    private fun digest(value: String): String? = value.takeIf { it.matches(Regex("sha256:[a-f0-9]{64}")) }
    @Synchronized private fun put(task: PullTask, force: Boolean) {
        @Suppress("NAME_SHADOWING") val task = task.copy(message = PullTaskMessages.detail(task.message))
        val previous = tasks.value.find { it.id == task.id }
        val next = if (previous == null) listOf(task) + tasks.value else tasks.value.map { if (it.id == task.id) task else it }
        val now = System.currentTimeMillis()
        if (force || previous?.stage != task.stage || now - (savedAt[task.id] ?: 0) >= 1000) {
            atomicJson(file(task.id), task.json()); savedAt[task.id] = now
        }
        tasks.value = next // Existing rows keep their creation position, including progress events.
    }
    @Synchronized fun get(id: String): PullTask = tasks.value.first { it.id == id }
    @Synchronized fun getOrNull(id: String): PullTask? = tasks.value.firstOrNull { it.id == id }
    @Synchronized fun create(id: String, reference: String) {
        file(id); require(reference.isNotBlank())
        require(tasks.value.none { it.id == id })
        val now = System.currentTimeMillis()
        val created = maxOf(now, (tasks.value.maxOfOrNull { it.createdAt } ?: 0) + 1)
        put(PullTask(id, reference, PullState.RUNNING, "resolve", "正在解析镜像…", updatedAt = now, createdAt = created), true)
    }
    @Synchronized fun begin(id: String) {
        val t = get(id)
        require(t.state in listOf(PullState.FAILED, PullState.PAUSED, PullState.INTERRUPTED)) { "任务正在运行或已完成" }
        put(t.copy(state = PullState.RUNNING, message = "继续下载…", updatedAt = System.currentTimeMillis()), true)
    }
    @Synchronized fun event(id: String, j: JSONObject) {
        val t = getOrNull(id) ?: return; if (t.state != PullState.RUNNING) return
        val next = t.copy(stage = j.optString("stage", t.stage), message = PullTaskMessages.detail(j.optString("message", t.message)),
            layers = if (!j.isNull("layers")) layers(j.getJSONArray("layers")) else t.layers,
            imageDigest = digest(j.optString("imageDigest")) ?: t.imageDigest, updatedAt = System.currentTimeMillis())
        put(next, false)
    }
    @Synchronized fun finish(id: String, successful: Boolean, message: String) {
        val t = getOrNull(id) ?: return; if (t.state != PullState.RUNNING) return
        put(t.copy(state = if (successful) PullState.DONE else PullState.FAILED,
            message = if (successful) PullTaskMessages.detail(message) else PullTaskMessages.failure(message, t.stage),
            updatedAt = System.currentTimeMillis()), true)
    }
    /** Runner-final fallback only: a failed snapshot must not leave a finished task RUNNING. */
    @Synchronized internal fun failedInMemory(id: String, message: String) {
        val t = getOrNull(id) ?: return; if (t.state != PullState.RUNNING) return
        val failed = t.copy(state = PullState.FAILED,
            message = PullTaskMessages.detail("任务状态未保存；仅本次会话标记失败：$message"), updatedAt = System.currentTimeMillis())
        tasks.value = tasks.value.map { if (it.id == id) failed else it }
    }
    @Synchronized fun completed(id: String, message: String) {
        val t = getOrNull(id) ?: return
        put(t.copy(state = PullState.DONE, message = PullTaskMessages.detail(message), updatedAt = System.currentTimeMillis()), true)
    }
    @Synchronized fun paused(id: String) = stopped(id, PullState.PAUSED, "已暂停；缓存保留，可继续下载")
    @Synchronized fun interrupted(id: String) = stopped(id, PullState.INTERRUPTED, "任务中断；缓存保留，可继续下载")
    @Synchronized fun failedCleanup(id: String, message: String) = stopped(id, PullState.FAILED, message)
    private fun stopped(id: String, state: PullState, message: String) {
        val t = getOrNull(id) ?: return; if (t.state == PullState.DONE) return
        put(t.copy(state = state, message = PullTaskMessages.detail(message), updatedAt = System.currentTimeMillis()), true)
    }
    @Synchronized fun remove(id: String) {
        val f = file(id)
        java.nio.file.Files.deleteIfExists(f.toPath())
        java.nio.file.Files.deleteIfExists(File(root, "$id.json.tmp").toPath())
        savedAt.remove(id); tasks.value = tasks.value.filterNot { it.id == id }
    }
}
