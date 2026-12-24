package dev.prootdesk

import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import org.json.JSONObject

// The bundled core emits a stage and human-readable text, without a separate image error code.
// Match whole diagnostics at this boundary only. Unknown messages must not become client hints.
private fun importProblem(message: String): OperationProblem? = when (message.removePrefix("prepare new destination: ")) {
    "Docker-save reference matches multiple images",
    "Docker-save is ambiguous or requested reference is absent; select an existing RepoTag" -> OperationProblem.DOCKER_REFERENCE
    "OCI index is ambiguous or requested reference is absent" -> OperationProblem.OCI_REFERENCE
    "archive is neither Docker-save nor OCI image layout" -> OperationProblem.IMAGE_FORMAT
    else -> null
}

private fun eventLevel(stage: String, event: JSONObject?): TaskLevel = when {
    stage == "retry" || stage == "mirror-error" -> TaskLevel.WARN
    stage == "error" || stage == "failed" || event?.optString("type") == "error" ||
        event?.optString("level").equals("error", true) -> TaskLevel.ERROR
    event?.optString("level").equals("warn", true) -> TaskLevel.WARN
    else -> TaskLevel.INFO
}

/** Runs one-shot Go commands and retains failed cleanup targets until the child and its IO settle. */
internal class CoreRunner(
    private val scope: CoroutineScope,
    private val activity: EngineActivity,
    private val runtime: ProcessRuntime,
) {
    private val unreapedCores = ConcurrentHashMap.newKeySet<Process>()
    private val coreReaders = ConcurrentHashMap<Process, Job>()
    private val coreTargets = ConcurrentHashMap<Process, String>()
    private val coreNamespaceTargets = ConcurrentHashMap<Process, List<String>>()

    fun settledCore(p: Process): Boolean = !p.isAlive && coreReaders[p]?.isCompleted != false && runtime.ioClosed(p)
    suspend fun run(args: List<String>, extraEnv: Map<String, String> = emptyMap(), run: PullRun? = null,
        namespaceTargets: List<String> = emptyList(), onEvent: (JSONObject) -> Unit = {}) {
        activity.begin()
        var p: Process? = null
        try {
            check(run?.stopRequested != true) { "拉取已停止" }
            currentCoroutineContext().ensureActive()
            activity.service(strict = true)
            p = runtime.launchCore(args, extraEnv)
            run?.process = p // Register even if cancellation arrived during launch().
            val target = when (args.firstOrNull()) {
                "pull", "clone", "container-restore", "image-import", "copy-path", "image-export" -> args.getOrNull(2)
                "volume-init", "mount-init" -> args.getOrNull(3)
                else -> null
            }
            target?.let { coreTargets[p] = File(it).canonicalPath }
            if (namespaceTargets.isNotEmpty()) coreNamespaceTargets[p] = namespaceTargets
            val process = p
            if (run?.stopRequested == true) throw CancellationException("拉取已停止")
            currentCoroutineContext().ensureActive()
            val command = args.first()
            val channel = if (command == "pull") LogSource.PULL else LogSource.ENGINE
            val containerArchive = command == "container-backup" || command == "container-restore"
            val fileOperation = command.startsWith("fs-")
            val logScope = when {
                containerArchive || fileOperation -> null
                command == "image-import" -> target?.let { File(it).name }
                else -> File(args.last()).name
            }
            activity.task("$command 开始", channel, logScope)
            var lastPullOutput: String? = null
            var pullFailure: String? = null
            var imageProblem: OperationProblem? = null
            var archiveFailure: BrowserFileFailure? = null
            val reading = scope.async(start = CoroutineStart.LAZY) {
                runInterruptible {
                    process.inputStream.bufferedReader().use { reader -> reader.forEachLine { line ->
                        val current = run == null || run.isCurrent()
                        if (current) {
                            val ev = runCatching { JSONObject(line) }.getOrNull()
                            val stage = ev?.optString("stage").orEmpty()
                            val level = eventLevel(stage, ev)
                            if (command == "pull") {
                                val message = ev?.optString("message").orEmpty()
                                val detail = PullTaskMessages.detail(if (message.isNotBlank()) message else line)
                                if (detail.isNotBlank()) {
                                    lastPullOutput = if (stage.isNotBlank() && message.isNotBlank()) "$stage: $detail" else detail
                                    if (stage in listOf("error", "failed", "mirror-error") || ev?.optString("level").equals("error", true))
                                        pullFailure = lastPullOutput
                                }
                            }
                            // File callbacks throw on a rejected operation. Log just its category before invoking them.
                            if (fileOperation) activity.task("fs: ${ev?.optString("type", "event") ?: "event"}", channel, logScope, level)
                            if (ev != null) onEvent(ev)
                            if (fileOperation) return@forEachLine
                            if (containerArchive) {
                                // Archive entries and provider errors can contain private filenames.
                                if (ev?.optString("stage") == "error") {
                                    archiveFailure = browserFileFailure(ev.optString("message"))
                                }
                                return@forEachLine
                            }
                            if (command == "image-import" && stage == "error") {
                                imageProblem = importProblem(ev?.optString("message").orEmpty())
                            }
                            val text = when {
                                command == "image-import" && level == TaskLevel.ERROR -> when (imageProblem) {
                                    OperationProblem.DOCKER_REFERENCE -> "image-import: Select an existing Docker RepoTag"
                                    OperationProblem.OCI_REFERENCE -> "image-import: Select an existing OCI tag or digest"
                                    OperationProblem.IMAGE_FORMAT -> "image-import: Expected a Docker-save or OCI image archive"
                                    else -> "image-import: Archive import failed"
                                }
                                ev != null && ev.has("message") -> "$stage: ${ev.optString("message")}"
                                else -> line
                            }
                            if (ev == null || !ev.has("layers") || level != TaskLevel.INFO ||
                                stage in listOf("resolve", "mirror", "extract", "complete")) {
                                activity.task(text, channel, logScope, level)
                            }
                        }
                    } }
                }
            }
            coreReaders[process] = reading; run?.reader = reading; reading.start()
            reading.await()
            val exit = awaitProcessExit(process)
            if (exit != 0 && containerArchive) {
                activity.task("$command failed (exit $exit)", level = TaskLevel.ERROR)
                throw archiveFailure ?: BrowserFileFailure(R.string.files_unknown)
            }
            if (exit != 0) imageProblem?.let { throw OperationRejected(it, "Image operation failed. See task log.") }
            check(exit == 0) {
                if (args.firstOrNull() == "pull") {
                    val detail = pullFailure ?: lastPullOutput
                    if (detail.isNullOrBlank()) "Image operation failed. See task log." else "Image operation failed: $detail"
                } else "Image operation failed. See task log."
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    p?.let { process ->
                        try {
                            if (run?.stopRequested == true) runtime.closeProcessIo(process)
                            runtime.terminate(process)
                            drainCore(process)
                            runtime.closeProcessIo(process)
                        } finally {
                            if (settledCore(process)) {
                                release(process)
                            } else unreapedCores.add(process)
                        }
                    }
                } finally { activity.end(); activity.service() }
            }
        }
    }

    private suspend fun drainCore(p: Process) { runtime.drainReader(p, coreReaders[p]) }
    fun coreTargetIdle(file: File): Boolean =
        targetIdle(runCatching { file.canonicalPath }.getOrElse { file.absolutePath })

    private fun targetIdle(path: String) = unreapedCores.none { process ->
        val targets = listOfNotNull(coreTargets[process]) + coreNamespaceTargets[process].orEmpty()
        targets.any { target -> target == path || target.startsWith("$path/") || path.startsWith("$target/") }
    }

    fun requireCoreTargetIdle(file: File) {
        require(targetIdle(file.canonicalPath)) { "该对象仍有核心进程或IO未收尾，不能修改或删除" }
    }

    fun cleanupFileTemps(vararg files: File) {
        files.forEach { file ->
            val path = file.canonicalPath
            if (unreapedCores.none { coreTargets[it] == path || coreNamespaceTargets[it].orEmpty().contains(path) }) Files.deleteIfExists(file.toPath())
        }
    }

    val pendingCount get() = unreapedCores.size

    fun pendingTarget(path: String) = unreapedCores.any { coreTargets[it] == path }

    fun busyTarget(path: String) = unreapedCores.any { coreTargets[it] == path && !settledCore(it) }

    // A stop may race launch. Close pipes before waiting, then re-read the handle after join.
    suspend fun stopPull(run: PullRun) {
        run.process?.let { p ->
            runCatching { runtime.closeProcessIo(p) }
            runtime.terminate(p)
            drainCore(p)
            runtime.closeProcessIo(p)
            if (settledCore(p)) unreapedCores.remove(p)
        }
        check(withTimeoutOrNull(2000) { run.job.join(); true } == true) { "拉取进程启动/IO收尾尚未完成；没有假装停止" }
        run.process?.let { p ->
            check(settledCore(p)) { "拉取进程或读取IO仍未停止" }
            release(p)
        }
        check(run.reader?.isCompleted != false) { "拉取读取IO仍未停止" }
    }

    private fun release(p: Process) {
        unreapedCores.remove(p)
        coreReaders.remove(p)
        coreTargets.remove(p)
        coreNamespaceTargets.remove(p)
        runtime.forgetIo(p)
    }

    suspend fun shutdown() {
        unreapedCores.toList().forEach { p ->
            runtime.terminate(p)
            drainCore(p)
            runtime.closeProcessIo(p)
            check(settledCore(p))
            release(p)
        }
    }
}
