package dev.prootdesk

import android.content.Context
import android.net.Uri
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class Status { STOPPED, STARTING, RUNNING, STOPPING, ERROR }
data class ImageRecord(val id: String, val reference: String, val digest: String, val defaults: ImageDefaults = ImageDefaults(), val addedAt: Long? = null,
    val downloadBytes: Long? = null, val canConfirmArchive: Boolean = false)
data class ContainerRecord(
    val id: String, val name: String, val imageId: String, val image: String,
    val state: Status = Status.STOPPED, val exitCode: Int? = null, val error: String? = null,
    val workdir: String = "/", val ports: List<String> = emptyList(), val imageBytes: Long? = null,
    val mounts: List<VolumeMount> = emptyList(),
    val upgradeFromId: String? = null, val supersededById: String? = null,
    val defaultOpenPort: String? = null,
)

data class UpgradeTask(val id: String, val containerId: String, val state: String, val message: String,
    val reference: String? = null, val imageId: String? = null, val candidateId: String? = null,
    val createdAt: Long = System.currentTimeMillis(), val updatedAt: Long = createdAt)

/** Test seams are internal; production uses real Android processes and foreground service. */
class Engine internal constructor(
    private val context: Context,
    launch: ((ProcessBuilder) -> Process)? = null,
    private val syncService: (Context) -> Unit = { ContainerService.sync(it) },
) {
    // Controlled JVM launchers keep their Process fixture semantics. Real runtime
    // children always use the native owner; Android's destroyForcibly may fall
    // back to destroy, and either method can block while closing a pipe reader.
    private val useRuntimeSupervisor = launch == null
    private val launch: (ProcessBuilder) -> Process = launch ?: { it.start() }
    companion object {
        @Volatile private var instance: Engine? = null
        fun get(c: Context): Engine = instance ?: synchronized(this) {
            instance ?: Engine(c.applicationContext).also { instance = it }
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val home = context.filesDir
    internal val lifecycleSettings = ContainerLifecycleSettings(context)
    private val launchPoliciesApplied = java.util.concurrent.atomic.AtomicBoolean(false)
    private val automaticRestarts = ConcurrentHashMap<String, Job>()
    private val automaticRestartAttempts = ConcurrentHashMap<String, Int>()
    private val requestedStops = ConcurrentHashMap.newKeySet<Process>()
    @Volatile private var automationClosing = false
    private val imageRoot = File(home, "images").apply { mkdirs() }
    private val containerRoot = File(home, "containers").apply { mkdirs() }
    private val volumeMutex = Mutex()
    private val unreapedCores = ConcurrentHashMap.newKeySet<Process>()
    private val volumeStore = VolumeStore(home, { target -> coreTargetIdle(target) }) { core(it) }
    private val runtimeMountMutex = Mutex()
    private val reservedSources = ConcurrentHashMap<String, String>()
    private val pendingImportRoot = File(home, "image-import-pending").apply { mkdirs() }
    private val pendingImages = ConcurrentHashMap.newKeySet<String>().apply {
        pendingImportRoot.listFiles().orEmpty().filter { it.extension == "json" && it.nameWithoutExtension.matches(Regex("[A-Za-z0-9-]{1,64}")) }.forEach { add(it.nameWithoutExtension) }
    }
    private val transferIo = TransferIo(scope) { service() }
    internal var uriInput: (Uri) -> InputStream? = { context.contentResolver.openInputStream(it) }
    internal var uriOutput: (Uri) -> OutputStream? = { context.contentResolver.openOutputStream(it, "w") }
    val volumes = MutableStateFlow<List<VolumeRecord>>(emptyList())
    val volumeAuditFailed = MutableStateFlow(false)
    internal fun auditedVolumes(): List<VolumeRecord> {
        val result = volumes.value
        check(!volumeAuditFailed.value && result.none { it.references < 0 }) { "卷引用信息不完整，请检查容器元数据" }
        return result
    }
    private val journal = JournalStore(home)
    internal val crashRecovery = CrashRecovery(home)
    internal val documentTransfers = DocumentTransfers(scope, { service() }) { clientEvent(it, true) }
    private val downloadSettings = DownloadSettings(home)
    private val pullTaskStore = PullTaskStore(home)
    private val createTaskStore = CreateTaskStore(home)
    // Workers are registered before crossing this gate. Only cleanup holds it during IO.
    private val pullCacheMutex = Mutex()
    private val createJobs = ConcurrentHashMap<String, Job>()
    private val createRegistryLock = Any()
    private var createAccepting = true
    val pullTasks get() = pullTaskStore.tasks
    val logEntries get() = journal.entries
    val mirrorSources get() = downloadSettings.mirrors
    val ipFamilies get() = downloadSettings.ipFamilies
    fun setIpFamilies(ipv4: Boolean, ipv6: Boolean) {
        downloadSettings.setIpFamilies(ipv4, ipv6); journal.append(LogSource.CLIENT, "已更新镜像下载地址族策略")
    }
    fun setMirrorSources(values: List<String>) { downloadSettings.setMirrors(values); journal.append(LogSource.CLIENT, "已更新镜像加速源") }
    fun clientEvent(action: String, failed: Boolean = false) { journal.append(LogSource.CLIENT, action, if (failed) "ERROR" else "INFO") }
    private val native = File(context.applicationInfo.nativeLibraryDir)
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val processes = ConcurrentHashMap<String, Process>()
    private val sessions = ConcurrentHashMap<String, MutableSet<Process>>()
    private val readers = ConcurrentHashMap<Process, Job>()
    private val execReaders = ConcurrentHashMap<Process, Job>()
    private val terminalStore = TerminalStore()
    private val terminalUiStateDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { NativeTerminalUiState(this) }
    internal val nativeTerminalUiState: NativeTerminalUiState get() = terminalUiStateDelegate.value
    val terminalSessions: kotlinx.coroutines.flow.StateFlow<List<TerminalSessionRecord>> get() = terminalStore.sessions
    internal var terminalInputAckTimeoutMs: Long = 5000
    private class TerminalInput(val bytes: Int, val protectedLine: Boolean, val accepted: CompletableDeferred<Unit> = CompletableDeferred())
    private class TerminalRun(val id: String, val containerId: String, val process: Process) {
        val ready = CompletableDeferred<Unit>()
        val writerMutex = Mutex()
        val inputLock = Any()
        val pendingInputs = mutableMapOf<Long, TerminalInput>()
        var nextInputRequestId = 1L
        val writes = ConcurrentHashMap.newKeySet<Job>()
        @Volatile var stopping = false
        @Volatile var error: String? = null
        @Volatile var reportedExit: Int? = null
        lateinit var reader: Deferred<Unit>
    }
    private val terminalRuns = ConcurrentHashMap<String, TerminalRun>()
    private val exitJobs = ConcurrentHashMap<Process, Job>()
    private class PullRun(val id: String) {
        lateinit var job: Job
        val result = CompletableDeferred<Unit>()
        @Volatile var stopRequested = false
        @Volatile var process: Process? = null
        @Volatile var reader: Job? = null
    }
    private val pullRuns = ConcurrentHashMap<String, PullRun>()
    private val coreReaders = ConcurrentHashMap<Process, Job>()
    private val coreTargets = ConcurrentHashMap<Process, String>()
    private val coreNamespaceTargets = ConcurrentHashMap<Process, List<String>>()
    private val ioClosers = ConcurrentHashMap<Process, Deferred<Unit>>()
    private val terminationLocks = ConcurrentHashMap<Process, Mutex>()
    private val runtimeControls = RuntimeControls(home, scope)
    private val inventory = Mutex()
    private var activeTasks = 0
    private val upgradeRoot = File(home, "upgrade-tasks").apply { mkdirs() }
    private val upgradeRows = MutableStateFlow(loadUpgradeTasks())
    val upgradeTasks: kotlinx.coroutines.flow.StateFlow<List<UpgradeTask>> get() = upgradeRows
    private class UpgradeRun(val id: String, val containerId: String) { lateinit var job: Deferred<String> }
    private val upgradeRuns = ConcurrentHashMap<String, UpgradeRun>()
    val images = MutableStateFlow<List<ImageRecord>>(emptyList())
    val containers = MutableStateFlow<List<ContainerRecord>>(emptyList())
    val taskLog = MutableStateFlow("")
    private val activeRestores = ConcurrentHashMap.newKeySet<String>()
    internal val restoreReviews = MutableStateFlow<List<RestoreReview>>(emptyList())
    val pendingReviews = MutableStateFlow<List<CreateTask>>(emptyList())
    val createRecoveryIssues = MutableStateFlow<List<String>>(emptyList())
    init {
        recoverCandidateDeletes()
        recoverImports()
        refresh()
        reconcileCreates()
        recheckRestores()
    }

    private fun recheckRestores() {
        restoreReviews.value = pendingRestores(home, volumeStore, activeRestores)
    }

    internal suspend fun cleanupRestore(row: RestoreReview) = withContext(Dispatchers.IO) {
        volumeMutex.withLock { runtimeMountMutex.withLock { inventory.withLock {
            check(row in restoreReviews.value && row.id !in activeRestores && row.state != RestoreReview.State.BLOCKED)
            val tx = RestoreTransaction(home, row.id)
            try {
                requireCoreTargetIdle(tx.work)
                check(transferIo.idle)
                val sources = row.removable.map { key ->
                    if (key.startsWith("workspace:")) VolumeMount("", "/data", MountSource.WORKSPACE, key.substringAfter(':'))
                    else VolumeMount(key, "/data")
                }
                requireSourcesUnreserved(sources)
                withContext(NonCancellable) { tx.cleanup(volumeStore, row) }
            } finally {
                refresh()
                recheckRestores()
            }
        } } }
    }

    // Only a published, readable container can resolve an interrupted create as successful.
    // A missing legacy meta.json is ambiguous even when there is a matching task ID.
    private fun reconcileCreates() {
        val entries = containerRoot.listFiles() ?: return
        val issues = sortedSetOf<String>()
        val visible = containers.value.associateBy { it.id }
        entries.forEach { entry ->
            when {
                entry.name.startsWith(".creating-") || entry.name.startsWith(".staging-clone-") -> issues.add(entry.name)
                !entry.name.startsWith(".") && entry.name !in visible -> issues.add(entry.name)
            }
        }
        for (row in createTaskStore.unresolvedTasks()) {
            val id = row.containerId
            val published = visible[id]
            if (published?.imageId == row.imageId && !hasCreateStage(id) &&
                Files.isDirectory(File(dir(id), "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS) &&
                runCatching { meta(id).getJSONArray("mounts") }.isSuccess) {
                runCatching { createTaskStore.update(row.id, "SUCCEEDED", "committed", "已核对容器提交结果") }
                    .onFailure { issues.add(id) }
            } else if (published != null || !Files.notExists(dir(id).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                issues.add(id)
            } else if (!hasCreateStage(id)) {
                issues.add("未找到容器目录，创建任务待核对：" + row.id)
            }
        }
        pendingReviews.value = createTaskStore.unresolvedTasks()
        createRecoveryIssues.value = issues.toList()
    }

    suspend fun archiveReviewedTask(row: CreateTask) = reviewCreate(row, restore = false)

    suspend fun restoreInterruptedTask(row: CreateTask) = reviewCreate(row, restore = true)

    private suspend fun reviewCreate(row: CreateTask, restore: Boolean) = withContext(Dispatchers.IO) {
        volumeMutex.withLock {
            inventory.withLock {
                val id = row.containerId
                val stage = createStage(id)
                check(row in createTaskStore.unresolvedTasks() && !createJobs.containsKey(row.id))
                requireCoreTargetIdle(stage)
                val target = dir(id).toPath()
                check(Files.notExists(target, LinkOption.NOFOLLOW_LINKS))
                if (restore) {
                    check(row.state == CreateTaskStore.INTERRUPTED)
                    val entries = checkNotNull(containerRoot.listFiles())
                    check(entries.none { it.name.startsWith(".staging-clone-.creating-$id-") ||
                        it.name.startsWith(".staging-clone-$id-") })
                    config(stage).getString("image")
                    check(Files.isDirectory(File(stage, "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS))
                    val file = File(stage, "meta.json")
                    check(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
                    val metadata = JSONObject(file.readText())
                    check(metadata.getString("imageId") == row.imageId && metadata.getString("name").isNotBlank())
                    check(metadata.getInt("schemaVersion") == 3)
                    volumeStore.readMounts(metadata, id).forEach { volumeStore.source(it) }
                    Files.move(stage.toPath(), target, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                } else {
                    check(!hasCreateStage(id))
                    createTaskStore.archive(row.id)
                }
                refresh()
                reconcileCreates()
                check(row !in pendingReviews.value)
            }
        }
    }

    suspend fun recheckCreates() = withContext(Dispatchers.IO) {
        volumeMutex.withLock {
            inventory.withLock { refresh(); reconcileCreates(); recheckRestores() }
        }
    }

    private fun id() = UUID.randomUUID().toString()
    private fun valid(id: String) { require(id.matches(Regex("[a-zA-Z0-9-]{1,64}"))) { "Invalid object ID" } }
    private fun imageDir(id: String): File { valid(id); return File(imageRoot, id) }
    private fun dir(id: String): File { valid(id); return File(containerRoot, id) }
    private fun lock(id: String) = locks.computeIfAbsent(id) { Mutex() }
    private fun meta(id: String): JSONObject {
        val d = dir(id); val file = File(d, "meta.json")
        require(Files.isDirectory(d.toPath(), LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) { "容器元数据不是安全普通文件" }
        return JSONObject(file.readText())
    }
    private fun config(d: File): JSONObject {
        val file = File(d, "config.json")
        require(Files.isDirectory(d.toPath(), LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) { "对象配置不是安全普通文件" }
        return JSONObject(file.readText())
    }
    private fun strings(j: JSONArray?): List<String> = if (j == null) emptyList() else (0 until j.length()).map { j.getString(it) }
    private fun save(file: File, j: JSONObject) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        writeSyncedJson(tmp, j)
        check(tmp.renameTo(file)) { "Metadata commit failed" }
    }
    private fun recoverySave(file: File, j: JSONObject) {
        val temp = File.createTempFile(".metadata-recovery-", ".json", file.parentFile)
        try { writeSyncedJson(temp, j); check(temp.renameTo(file)) { "恢复元数据写入失败" } }
        finally { temp.delete() }
    }
    private fun defaultsFor(c: JSONObject, imageId: String): ImageDefaults {
        val base = ImageDefaults.from(c)
        val digest = c.optString("digest")
        if (digest.isBlank()) return base // Missing identity is not proof of a matching image.
        val stored = images.value.firstOrNull { it.id == imageId && it.digest == digest }?.defaults ?: return base
        // JSONObject.has is true for JSON null. Only explicit non-null fields,
        // including empty arrays, override newly completed image metadata.
        return base.copy(ports = if (!c.isNull("exposedPorts")) base.ports else stored.ports,
            volumeTargets = if (!c.isNull("volumes")) base.volumeTargets else stored.volumeTargets,
            rootfsBytes = base.rootfsBytes ?: stored.rootfsBytes)
    }
    private fun refresh() {
        val pulled = pullTasks.value.mapTo(hashSetOf()) { it.id }
        images.value = imageRoot.listFiles().orEmpty().filter { !it.name.startsWith(".") && it.name !in pendingImages && it.isDirectory }.mapNotNull { d ->
            runCatching {
                val c = config(d); val local = ImageLocalMetadata.read(d)
                ImageRecord(d.name, c.getString("image"), c.optString("digest"), ImageDefaults.from(c), local.addedAt,
                    local.downloadBytes, local.canConfirmArchive(c, d.name in pulled))
            }.getOrNull()
        }
        val old = containers.value.associateBy { it.id }
        containers.value = containerRoot.listFiles().orEmpty().filter { !it.name.startsWith(".") && it.isDirectory }.mapNotNull { d ->
            runCatching {
                val m = meta(d.name); val c = config(d); val prior = old[d.name]
                ContainerRecord(d.name, m.getString("name"), m.getString("imageId"), c.getString("image"),
                    when {
                        prior?.state in listOf(Status.STARTING, Status.RUNNING, Status.STOPPING) -> prior!!.state
                        m.optString("upgradeStatus") == "failed" -> Status.ERROR
                        else -> prior?.state ?: Status.STOPPED
                    },
                    prior?.exitCode ?: if (m.has("exitCode")) m.getInt("exitCode") else null,
                    prior?.error ?: m.optString("upgradeError").takeIf { it.isNotBlank() },
                    workdir = m.optString("workdir").ifBlank { ImageDefaults.from(c).workdir },
                    ports = if (!m.isNull("portsOverride")) strings(m.getJSONArray("portsOverride")) else defaultsFor(c, m.getString("imageId")).ports,
                    imageBytes = defaultsFor(c, m.getString("imageId")).rootfsBytes, mounts = volumeStore.readMounts(m, d.name),
                    upgradeFromId = m.optString("upgradeFromId").takeIf { it.isNotBlank() },
                    supersededById = m.optString("supersededById").takeIf { it.isNotBlank() },
                    defaultOpenPort = m.optString("defaultOpenPort").takeIf { it.isNotBlank() })
            }.getOrNull()
        }
        try {
            volumes.value = volumeStore.records(containerRoot)
            volumeAuditFailed.value = false
        } catch (_: Exception) {
            volumeAuditFailed.value = true
            // A broken container must not make healthy volumes disappear or look unused.
            volumes.value = runCatching { volumeStore.unverifiedRecords() }
                .getOrElse { volumes.value.map { row -> row.copy(references = -1) } }
        }
    }
    private suspend fun state(id: String, status: Status, exit: Int? = null, error: String? = null) {
        inventory.withLock { containers.value = containers.value.map { if (it.id == id) it.copy(state = status, exitCode = exit, error = error) else it } }
        journal.append(LogSource.ENGINE, "容器 ${id.take(8)} 状态 ${status.name}", if (status == Status.ERROR) "ERROR" else "INFO", id)
    }
    private fun task(line: String, source: LogSource = LogSource.ENGINE, scopeId: String? = null) {
        val safe = if (source == LogSource.PULL) PullTaskMessages.detail(line) else JournalStore.sanitize(line).take(8192)
        synchronized(taskLog) { taskLog.value = (taskLog.value + safe + "\n").takeLast(32768) }
        journal.append(source, safe, if (safe.startsWith("[") || safe.contains("failed", true)) "WARN" else "INFO", scopeId)
    }
    private fun pullDetail(raw: String): String = PullTaskMessages.detail(raw)
    private fun baseEnv(): Map<String, String> {
        val compat = File(home, "compatlib").apply { mkdirs() }
        synchronized(this) {
            val talloc = File(compat, "libtalloc.so.2")
            if (!talloc.exists()) File(native, "libtalloc.so").copyTo(talloc)
        }
        return mapOf("PROOT_TMP_DIR" to context.cacheDir.path, "PROOT_NO_SECCOMP" to "1",
            "PROOT_LOADER" to File(native, "libproot-loader.so").path,
            "PROOT_LOADER_32" to File(native, "libproot-loader32.so").path,
            "LD_LIBRARY_PATH" to "${compat.path}:${native.path}", "PROOTDESK_DNS" to "223.5.5.5")
    }
    private fun builder(argv: List<String>, env: Map<String, String> = emptyMap()) = ProcessBuilder(argv).redirectErrorStream(true).apply {
        environment().clear(); environment().putAll(env); environment().putAll(baseEnv())
        if (argv.firstOrNull()?.endsWith("libcore.so") == true) {
            environment()["PROOTDESK_MIRRORS"] = JSONArray(downloadSettings.mirrors.value).toString()
            environment()["PROOTDESK_CACHE"] = File(home, "download-cache").path
            val families = downloadSettings.ipFamilies.value
            environment()["PROOTDESK_IPV4"] = if (families.ipv4) "1" else "0"
            environment()["PROOTDESK_IPV6"] = if (families.ipv6) "1" else "0"
        }
    }
    private fun service(strict: Boolean = false) {
        try { syncService(context) } catch (e: Exception) {
            task("[service] ${e.message}")
            if (strict) throw e
        }
    }
    fun activityCount(): Int = processes.size + sessions.values.sumOf { it.size } + createJobs.size + automaticRestarts.size + synchronized(this) { activeTasks } + unreapedCores.size + transferIo.pendingCount

    /** Apply launch choices once per process, even if Android recreates the Activity. */
    fun startConfiguredContainers() {
        if (!launchPoliciesApplied.compareAndSet(false, true)) return
        scope.launch { restoreAutomation(boot = false, appLaunch = true) }
    }

    private fun knownContainerIds() = containers.value.mapTo(hashSetOf()) { it.id }

    internal fun restoreAutomation(boot: Boolean, appLaunch: Boolean = false) {
        runCatching { lifecycleSettings.reconcile(knownContainerIds()) }
            .onFailure { clientEvent("自动化定时任务恢复失败", true) }
        if ((!boot && !appLaunch) || lifecycleSettings.automationPaused.value) return
        val generation = lifecycleSettings.pauseGeneration
        val ids = ContainerLifecyclePolicyRules.startupCandidates(containers.value, lifecycleSettings.policies.value, boot)
        if (ids.isEmpty()) return
        dispatchAutomation {
            for (id in ids) {
                if (lifecycleSettings.automationPaused.value || generation != lifecycleSettings.pauseGeneration) break
                try {
                    automate(id, AutomationAction.START) {
                        val policy = lifecycleSettings.policies.value[id]
                        generation == lifecycleSettings.pauseGeneration &&
                            (if (boot) policy?.startOnDeviceBoot else policy?.startOnAppLaunch) == true
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    clientEvent("自动启动容器失败（${error.javaClass.simpleName}）", true)
                }
            }
        }
    }

    internal fun runScheduledAction(id: String) {
        val generation = lifecycleSettings.pauseGeneration
        val row = lifecycleSettings.claim(id, knownContainerIds()) ?: return
        dispatchAutomation {
            automate(row.containerId, row.action) {
                lifecycleSettings.pauseGeneration == generation && lifecycleSettings.schedules.value.any { it === row }
            }
        }
    }

    /** Request foreground ownership before the receiver returns, without waiting for process IO. */
    private fun dispatchAutomation(work: suspend () -> Unit) {
        synchronized(this) { activeTasks++ }
        try {
            service(strict = true)
        } catch (error: Exception) {
            synchronized(this) { activeTasks-- }
            clientEvent("系统未允许启动自动化前台服务（${error.javaClass.simpleName}）", true)
            return
        }
        scope.launch {
            try { work() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { clientEvent("执行自动化任务失败（${error.javaClass.simpleName}）", true) }
        }.invokeOnCompletion {
            synchronized(this) { activeTasks-- }
            service()
        }
    }

    internal suspend fun automate(id: String, action: AutomationAction, valid: () -> Boolean): Boolean = lock(id).withLock {
        val row = containers.value.find { it.id == id } ?: return@withLock false
        fun permitted() = !automationClosing && !lifecycleSettings.automationPaused.value && valid() &&
            !upgradeRuns.containsKey(id) && row.supersededById.isNullOrBlank()
        if (!permitted() || row.state !in setOf(Status.RUNNING, Status.STOPPED)) return@withLock false
        when (action) {
            AutomationAction.START -> if (row.state == Status.STOPPED) {
                cancelAutomaticRestart(id)
                startLocked(id)
            }
            AutomationAction.STOP -> {
                // A failed container can be stopped while an automatic retry is still pending.
                if (row.state == Status.RUNNING) stopLocked(id) else cancelAutomaticRestart(id)
            }
            AutomationAction.RESTART -> {
                if (row.state == Status.RUNNING) stopLocked(id) else cancelAutomaticRestart(id)
                if (!permitted()) return@withLock false
                startLocked(id)
            }
        }
        true
    }

    internal suspend fun setLifecyclePolicy(id: String, policy: ContainerLifecyclePolicy) = lock(id).withLock {
        requireContainer(id)
        lifecycleSettings.set(id, policy)
        if (!policy.restartAfterFailure) cancelAutomaticRestart(id)
        service()
    }

    internal suspend fun saveSchedule(row: ContainerSchedule) = lock(row.containerId).withLock {
        requireContainer(row.containerId)
        lifecycleSettings.saveSchedule(row)
    }

    internal fun resumeAutomation() {
        try { lifecycleSettings.resumeAll(knownContainerIds()) } finally { service() }
    }

    internal fun pauseAutomation() {
        try { lifecycleSettings.pauseAll() }
        catch (_: Exception) { clientEvent("无法持久保存暂停状态或撤销全部闹钟，本次运行仍暂停自动化", true) }
        finally {
            cancelAllAutomaticRestarts()
            service()
        }
    }

    private fun cancelAllAutomaticRestarts() = synchronized(automaticRestarts) {
        automaticRestarts.values.toList().forEach { it.cancel() }
        automaticRestarts.clear()
        automaticRestartAttempts.clear()
    }

    private fun cancelAutomaticRestart(id: String) {
        automaticRestartAttempts.remove(id)
        automaticRestarts.remove(id)?.let { it.cancel(); service() }
    }

    /** Caller holds this container's lock throughout registration. */
    private fun scheduleAutomaticRestart(id: String, exitCode: Int) {
        synchronized(automaticRestarts) {
            if (automationClosing || lifecycleSettings.automationPaused.value || automaticRestarts.containsKey(id)) return
            val enabled = lifecycleSettings.policies.value[id]?.restartAfterFailure == true
            val previousAttempts = automaticRestartAttempts[id] ?: 0
            if (!ContainerLifecyclePolicyRules.shouldRestart(exitCode, enabled, previousAttempts)) return
            val nextAttempt = previousAttempts + 1
            val waitMs = ContainerLifecyclePolicyRules.restartDelayMs(nextAttempt) ?: return
            automaticRestartAttempts[id] = nextAttempt
            val job = scope.launch(start = CoroutineStart.LAZY) {
                delay(waitMs)
                lock(id).withLock {
                    if (automationClosing || lifecycleSettings.automationPaused.value ||
                        lifecycleSettings.policies.value[id]?.restartAfterFailure != true ||
                        upgradeRuns.containsKey(id) || automaticRestarts[id] !== currentCoroutineContext()[Job]) return@withLock
                    val row = containers.value.firstOrNull { it.id == id } ?: return@withLock
                    if (row.state == Status.STOPPED && row.supersededById.isNullOrBlank()) {
                        try { startLocked(id) }
                        catch (error: CancellationException) { throw error }
                        catch (error: Exception) {
                            clientEvent("容器异常退出后自动重启失败（${error.javaClass.simpleName}）", true)
                        } finally {
                            // An immediate exit can claim the next retry as soon as we unlock.
                            automaticRestarts.remove(id, currentCoroutineContext().job)
                        }
                    }
                }
            }
            automaticRestarts[id] = job
            job.invokeOnCompletion {
                automaticRestarts.remove(id, job)
                service()
            }
            job.start()
        }
    }
    internal fun execProcessCount(): Int = sessions.values.sumOf { it.size }
    private suspend fun awaitProcessExit(p: Process): Int {
        while (p.isAlive) delay(20)
        return p.exitValue() // Never call an unbounded waitFor during cleanup.
    }
    private fun settledCore(p: Process): Boolean = !p.isAlive && coreReaders[p]?.isCompleted != false && ioClosers[p]?.isCompleted != false
    private suspend fun core(args: List<String>, extraEnv: Map<String, String> = emptyMap(), run: PullRun? = null,
        namespaceTargets: List<String> = emptyList(), onEvent: (JSONObject) -> Unit = {}) {
        synchronized(this) { activeTasks++ }
        var p: Process? = null
        try {
            check(run?.stopRequested != true) { "拉取已停止" }
            currentCoroutineContext().ensureActive()
            service(strict = true)
            p = launch(builder(listOf(File(native, "libcore.so").path) + args, extraEnv))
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
            val channel = if (args.firstOrNull() == "pull") LogSource.PULL else LogSource.ENGINE
            task("${args.firstOrNull()} 开始", channel, File(args.last()).name)
            var lastPullOutput: String? = null
            var pullFailure: String? = null
            val containerArchive = args.first() == "container-backup" || args.first() == "container-restore"
            var archiveFailure: BrowserFileFailure? = null
            val reading = scope.async(start = CoroutineStart.LAZY) {
                runInterruptible {
                    process.inputStream.bufferedReader().use { reader -> reader.forEachLine { line ->
                        val current = run == null || (pullRuns[run.id] === run && !run.stopRequested)
                        if (current) {
                            val ev = runCatching { JSONObject(line) }.getOrNull()
                            if (args.firstOrNull() == "pull") {
                                val stage = ev?.optString("stage").orEmpty()
                                val message = ev?.optString("message").orEmpty()
                                val detail = pullDetail(if (message.isNotBlank()) message else line)
                                if (detail.isNotBlank()) {
                                    lastPullOutput = if (stage.isNotBlank() && message.isNotBlank()) "$stage: $detail" else detail
                                    if (stage in listOf("error", "failed", "mirror-error") || ev?.optString("level").equals("error", true))
                                        pullFailure = lastPullOutput
                                }
                            }
                            if (ev != null) onEvent(ev)
                            if (containerArchive) {
                                // Archive entries and provider errors can contain private filenames.
                                if (ev?.optString("stage") == "error") {
                                    archiveFailure = browserFileFailure(ev.optString("message"))
                                }
                                return@forEachLine
                            }
                            val text = if (args.firstOrNull()?.startsWith("fs-") == true && ev != null) "fs: ${ev.optString("type", "event")}" else if (ev != null && ev.has("message")) "${ev.optString("stage")}: ${ev.optString("message")}" else line
                            if (ev == null || !ev.has("layers") || ev.optString("stage") in listOf("resolve", "mirror", "mirror-error", "retry", "error", "extract", "complete")) task(text, channel, File(args.last()).name)
                        }
                    } }
                }
            }
            coreReaders[process] = reading; run?.reader = reading; reading.start()
            reading.await()
            val exit = awaitProcessExit(process)
            if (exit != 0 && containerArchive) {
                task("${args.first()} failed (exit $exit)")
                throw archiveFailure ?: BrowserFileFailure(R.string.files_unknown)
            }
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
                            if (run?.stopRequested == true) closeProcessIo(process)
                            terminate(process)
                            drainCore(process)
                            closeProcessIo(process)
                        } finally {
                            if (settledCore(process)) {
                                unreapedCores.remove(process); coreReaders.remove(process); coreTargets.remove(process); coreNamespaceTargets.remove(process); ioClosers.remove(process); terminationLocks.remove(process)
                            } else unreapedCores.add(process)
                        }
                    }
                } finally { synchronized(this@Engine) { activeTasks-- }; service() }
            }
        }
    }
    private fun startPullRun(id: String, begin: Boolean): PullRun {
        val run = PullRun(id)
        run.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                lock("pull-$id").withLock { runPull(run) }
                run.result.complete(Unit)
            } catch (e: Exception) {
                if (!run.stopRequested && e !is CancellationException)
                    pullTaskStore.failedInMemory(id, e.message ?: "拉取失败")
                run.result.completeExceptionally(e)
                if (!run.stopRequested && e !is CancellationException) task("[pull $id] ${e.message}", LogSource.PULL, id)
            }
        }
        check(pullRuns.putIfAbsent(id, run) == null) { "拉取进程正在运行或清理" }
        run.job.invokeOnCompletion { cause ->
            if (!run.result.isCompleted) run.result.completeExceptionally(cause ?: CancellationException("拉取已停止"))
            if (run.process?.let { settledCore(it) } != false && run.reader?.isCompleted != false) pullRuns.remove(id, run)
        }
        try {
            if (begin) pullTaskStore.begin(id)
        } catch (e: Exception) { run.job.cancel(); pullRuns.remove(id, run); throw e }
        return run
    }
    private fun newPull(ref: String): PullRun {
        check(scope.isActive) { "引擎已经关闭" }
        require(ref.isNotBlank()); val id = id()
        // Publish the control context before the task row can be observed/cancelled.
        val run = startPullRun(id, false)
        try { pullTaskStore.create(id, ref.trim()) }
        catch (e: Exception) { run.job.cancel(); pullRuns.remove(id, run); throw e }
        run.job.start(); return run
    }
    fun enqueuePull(ref: String): String = newPull(ref).id
    suspend fun pull(ref: String): String = withContext(Dispatchers.IO) {
        val run = newPull(ref)
        try { run.result.await(); run.id }
        catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) withContext(NonCancellable) { stopPull(run.id, remove = false, paused = false) }
            throw e
        }
    }
    // The native importer publishes a complete directory by rename. Never publish
    // malformed or partial objects, and never discard them just because a marker exists.
    private fun recoverImports() {
        for (id in pendingImages.toList()) {
            val marker = File(pendingImportRoot, "$id.json")
            runCatching {
                check(Files.isDirectory(pendingImportRoot.toPath(), LinkOption.NOFOLLOW_LINKS))
                check(Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS))
                check(JSONObject(marker.readText()).getString("id") == id)
                val dir = imageDir(id)
                if (Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    Files.delete(marker.toPath()); pendingImages.remove(id)
                    return@runCatching
                }
                val cfg = config(dir)
                check(cfg.getString("platform") == "linux/arm64" && cfg.getString("image").isNotBlank())
                check(cfg.getString("digest").matches(Regex("sha256:[a-f0-9]{64}")))
                check(Files.isDirectory(File(dir, "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS))
                ImageDefaults.from(cfg)
                Files.delete(marker.toPath()); pendingImages.remove(id)
                recordImageFacts(id)
                task("已恢复中断前完成导入的镜像", scopeId = id)
            }.onFailure { task("镜像导入中断，无法确认完整性，已保留原数据", scopeId = id) }
        }
    }
    private fun recordImageFacts(id: String, downloadBytes: Long? = null, recordAddition: Boolean = true) {
        runCatching { ImageLocalMetadata.record(imageDir(id), downloadBytes, if (recordAddition) System.currentTimeMillis() else null) }
            .onFailure { task("[image metadata $id] ${it.javaClass.simpleName}") }
    }
    private fun readyImage(task: PullTask): Boolean = runCatching {
        val d = imageDir(task.id); val c = config(d)
        c.getString("image") == task.reference && c.getString("platform") == "linux/arm64" &&
            (task.imageDigest == null || c.getString("digest") == task.imageDigest) &&
            java.nio.file.Files.isDirectory(File(d, "rootfs").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    }.getOrDefault(false)
    private suspend fun runPull(run: PullRun) {
        pullCacheMutex.withLock { currentCoroutineContext().ensureActive() }
        val id = run.id; val task = pullTaskStore.get(id)
        var pullExecuted = false
        try {
            if (!readyImage(task)) {
                pullExecuted = true
                val pin = task.imageDigest?.let { mapOf("PROOTDESK_PIN_DIGEST" to it) } ?: emptyMap()
                core(listOf("pull", task.reference, imageDir(id).canonicalPath), pin, run) { event ->
                    if (pullRuns[id] === run && !run.stopRequested) pullTaskStore.event(id, event)
                }
            }
            check(readyImage(pullTaskStore.getOrNull(id) ?: task)) { "引擎未生成完整镜像" }
            val completed = pullTaskStore.getOrNull(id) ?: task
            recordImageFacts(id, completed.layers.takeIf { it.isNotEmpty() }?.let { completed.totalBytes }, recordAddition = pullExecuted)
            inventory.withLock { refresh() }
            if (!run.stopRequested) {
                pullTaskStore.finish(id, true, "镜像已就绪")
                service()
            } else throw CancellationException("拉取已停止")
        } catch (e: Exception) {
            val ready = readyImage(pullTaskStore.getOrNull(id) ?: task)
            val reaped = run.process?.let { settledCore(it) } != false
            withContext(NonCancellable) {
                if (ready) {
                    val completed = pullTaskStore.getOrNull(id) ?: task
                    recordImageFacts(id, completed.layers.takeIf { it.isNotEmpty() }?.let { completed.totalBytes }, recordAddition = pullExecuted)
                    inventory.withLock { refresh() }
                }
                if (!run.stopRequested) {
                    pullTaskStore.finish(id, ready && reaped,
                        if (ready && reaped) "镜像已完成" else e.message ?: "拉取失败，可继续重试")
                    service()
                }
            }
            if (run.stopRequested || !ready || !reaped) throw e
        }
    }
    internal suspend fun storageReport(availableBytes: Long): StorageReport = withContext(Dispatchers.IO) {
        val scanContext = currentCoroutineContext()
        StorageInventory.scan(home, availableBytes, pullTasks.value) { scanContext.ensureActive() }
    }

    /** Explicitly removes only verified digest cache files, never images or task records. */
    internal suspend fun clearDownloadCache(preview: CachePreview): Long = withContext(Dispatchers.IO) {
        if (!pullCacheMutex.tryLock()) throw CacheBusy()
        try {
            if (pullRuns.isNotEmpty()) throw CacheBusy()
            StorageInventory.clear(home, pullTasks.value, preview)
        } finally {
            pullCacheMutex.unlock()
        }
    }
    private suspend fun resumeRun(id: String): PullRun = lock("pull-control-$id").withLock {
        check(scope.isActive) { "引擎已经关闭" }
        valid(id)
        val previous = pullRuns[id]
        if (previous != null) {
            val state = pullTaskStore.get(id).state
            require(state in listOf(PullState.FAILED, PullState.PAUSED, PullState.INTERRUPTED) &&
                previous.process?.let { settledCore(it) } != false && previous.reader?.isCompleted != false) {
                "拉取进程仍在运行或清理，请稍后重试"
            }
            check(withTimeoutOrNull(1000) { previous.job.join(); true } == true) { "上一代拉取仍在收尾" }
            pullRuns.remove(id, previous)
        }
        val run = startPullRun(id, true); run.job.start(); run
    }
    suspend fun resumePull(id: String) = withContext(Dispatchers.IO) { resumeRun(id); Unit }
    suspend fun retryPull(id: String) = withContext(Dispatchers.IO) {
        val run = resumeRun(id)
        try { run.result.await() }
        catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) withContext(NonCancellable) { stopPull(id, remove = false, paused = false) }
            throw e
        }
    }
    private suspend fun stopPull(id: String, remove: Boolean, paused: Boolean) = lock("pull-control-$id").withLock {
        valid(id)
        val task = pullTaskStore.getOrNull(id) ?: return@withLock
        val run = pullRuns[id]
        try {
            if (run != null) {
                run.stopRequested = true; run.job.cancel(CancellationException("用户停止拉取"))
                // Do NOT wait on pull-$id: its reader may be blocked waiting for us.
                run.process?.let { p ->
                    runCatching { closeProcessIo(p) }
                    terminate(p)
                    drainCore(p)
                    closeProcessIo(p)
                    if (settledCore(p)) unreapedCores.remove(p)
                }
                check(withTimeoutOrNull(2000) { run.job.join(); true } == true) { "拉取进程启动/IO收尾尚未完成；没有假装停止" }
                run.process?.let { p ->
                    check(settledCore(p)) { "拉取进程或读取IO仍未停止" }
                    unreapedCores.remove(p); coreReaders.remove(p); ioClosers.remove(p); terminationLocks.remove(p)
                }
                check(run.reader?.isCompleted != false) { "拉取读取IO仍未停止" }
                pullRuns.remove(id, run)
            }
            val complete = readyImage(pullTaskStore.getOrNull(id) ?: task)
            if (complete) inventory.withLock { refresh() }
            if (remove) pullTaskStore.remove(id) // Task only: never remove image/rootfs/blob/parts cache.
            else if (complete) pullTaskStore.completed(id, "镜像已提交，无需继续下载")
            else if (paused) pullTaskStore.paused(id) else pullTaskStore.interrupted(id)
            service()
        } catch (e: Exception) {
            try { pullTaskStore.failedCleanup(id, "停止未完成：${e.message}") }
            catch (persist: Exception) {
                if (persist is CancellationException) throw persist
                e.addSuppressed(persist)
                pullTaskStore.failedInMemory(id, "停止状态保存失败：${e.message}")
            }
            task("[pull cleanup $id] ${e.message}", LogSource.PULL, id)
            throw e
        }
    }
    suspend fun pausePull(id: String) = withContext(Dispatchers.IO + NonCancellable) { stopPull(id, remove = false, paused = true) }
    suspend fun removePull(id: String) = withContext(Dispatchers.IO + NonCancellable) { stopPull(id, remove = true, paused = false) }
    private fun createStage(id: String): File {
        valid(id)
        return File(containerRoot, ".creating-$id").absoluteFile
    }

    private fun requireStageAvailable(id: String) {
        require(Files.isDirectory(containerRoot.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            Files.notExists(dir(id).toPath(), LinkOption.NOFOLLOW_LINKS) &&
            Files.notExists(createStage(id).toPath(), LinkOption.NOFOLLOW_LINKS)) { "创建目标已存在或不可安全访问" }
    }

    private fun hasCreateStage(id: String): Boolean = containerRoot.listFiles()?.any {
        it.name == ".creating-$id" || it.name.startsWith(".staging-clone-.creating-$id-") ||
            it.name.startsWith(".staging-clone-$id-")
    } ?: true

    // Called under inventory. A same-filesystem rename is the sole publication point.
    private fun publishStage(id: String, metadata: JSONObject, stage: File = createStage(id)) {
        requireCoreTargetIdle(stage)
        config(stage).getString("image")
        require(Files.isDirectory(File(stage, "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS))
        require(Files.notExists(File(stage, "meta.json.tmp").toPath(), LinkOption.NOFOLLOW_LINKS))
        save(File(stage, "meta.json"), metadata)
        val target = dir(id).toPath()
        check(Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) { "容器目标目录已存在" }
        Files.move(stage.toPath(), target, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    private suspend fun cleanupCancelledCreate(operationId: String): Throwable? = withContext(NonCancellable) {
        val target = createStage(operationId)
        runCatching {
            check(unreapedCores.none { process -> coreTargets[process] == target.path && !settledCore(process) }) {
                "创建 $operationId 的核心进程或IO仍在收尾；保留目标与暂存目录，不自动重复创建"
            }
            CloneStagingCleanup.removeFor(containerRoot, operationId, creating = true)
            require(target.parentFile == containerRoot.absoluteFile) { "创建目标目录越界" }
            SafeFiles.deleteTree(target)
            inventory.withLock { refresh() }
        }.exceptionOrNull()?.also {
            task("[container-create $operationId] cleanup pending or failed: ${it.javaClass.simpleName}")
        }
    }

    val createTasks: kotlinx.coroutines.flow.StateFlow<List<CreateTask>> get() = createTaskStore.tasks

    fun launchContainerCreate(imageId: String, name: String, cmd: List<String>? = null,
        env: Map<String, String> = emptyMap(), workdir: String? = null,
        ports: List<String>? = null, mounts: List<MountRequest> = emptyList()): String {
        val taskId = id()
        val containerId = id()
        synchronized(createRegistryLock) {
            check(createAccepting && scope.isActive) { "引擎已经关闭" }
            createTaskStore.enqueue(taskId, containerId, imageId)
        }
        val safeCmd = cmd?.toList(); val safeEnv = env.toMap(); val safePorts = ports?.toList(); val safeMounts = mounts.toList()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val workerJob = currentCoroutineContext()[Job]!!
            synchronized(this@Engine) { activeTasks++ }
            try {
                service()
                synchronized(createRegistryLock) {
                    if (createTaskStore.get(taskId).state == CreateTaskStore.QUEUED)
                        createTaskStore.update(taskId, "RUNNING", "waiting-image-lock", "正在等待镜像锁")
                }
                val createdId = createWithId(containerId, imageId, name, safeCmd, safeEnv, workdir, safePorts, safeMounts) { stage ->
                    synchronized(createRegistryLock) {
                        if (createTaskStore.get(taskId).state == CreateTaskStore.RUNNING) {
                            runCatching { createTaskStore.update(taskId, "RUNNING", stage, when (stage) {
                                "clone" -> "正在复制镜像rootfs"
                                "mount-initialization" -> "正在初始化挂载和容器元数据"
                                "committed" -> "容器已提交"
                                else -> "正在处理容器创建"
                            }) }.onFailure { task("[container-create $taskId] stage status persistence failed") }
                        }
                    }
                    service()
                }
                synchronized(createRegistryLock) {
                    if (workerJob.isActive && createTaskStore.get(taskId).state == CreateTaskStore.RUNNING) {
                        runCatching { createTaskStore.update(taskId, "SUCCEEDED", "committed", "容器已创建") }
                            .onFailure { task("[container-create $taskId] succeeded as $createdId; terminal task status could not be saved") }
                    }
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    val target = dir(containerId)
                    val committed = runCatching { meta(containerId).getString("imageId") == imageId }.getOrDefault(false)
                    val hasStaging = hasCreateStage(containerId)
                    val unresolved = Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS) || hasStaging || e.suppressed.isNotEmpty() ||
                        unreapedCores.any { coreTargets[it] == createStage(containerId).canonicalPath && !settledCore(it) }
                    synchronized(createRegistryLock) {
                        runCatching {
                            createTaskStore.update(taskId, when { committed -> "SUCCEEDED"; unresolved -> "CLEANUP_PENDING"; else -> "CANCELLED" },
                                when { committed -> "committed"; unresolved -> "cleanup-pending"; else -> "cancelled" },
                                when { committed -> "取消到达前容器已提交，结果保留"; unresolved -> "取消已发出；目录状态待核对，请勿重复创建"; else -> "创建已取消并完成清理" })
                        }.onFailure { task("[container-create $taskId] cancellation status could not be saved") }
                    }
                }
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    val committed = runCatching { meta(containerId).getString("imageId") == imageId }.getOrDefault(false)
                    val unresolved = Files.exists(dir(containerId).toPath(), LinkOption.NOFOLLOW_LINKS) ||
                        hasCreateStage(containerId) || e.suppressed.isNotEmpty()
                    synchronized(createRegistryLock) {
                        runCatching { createTaskStore.update(taskId,
                            when { committed -> "SUCCEEDED"; unresolved -> "CLEANUP_PENDING"; else -> "FAILED" },
                            when { committed -> "committed"; unresolved -> "cleanup-pending"; else -> "failed" },
                            if (committed) "容器已提交，报告异常不回滚结果" else "创建失败，核对目录状态：${e.javaClass.simpleName}") }
                    }
                    task("[container-create $taskId] failed: ${e.javaClass.simpleName}")
                }
            } finally {
                synchronized(createRegistryLock) { createJobs.remove(taskId) }
                synchronized(this@Engine) { activeTasks-- }
                service()
            }
        }
        synchronized(createRegistryLock) {
            if (createTaskStore.get(taskId).state == CreateTaskStore.QUEUED && createAccepting && scope.isActive) {
                check(createJobs.putIfAbsent(taskId, job) == null)
                job.invokeOnCompletion {
                    synchronized(createRegistryLock) {
                        createJobs.remove(taskId, job)
                        val row = createTaskStore.getOrNull(taskId)
                        if (row?.state in setOf("QUEUED", "RUNNING", "CANCELLING")) {
                            runCatching { createTaskStore.update(taskId, "INTERRUPTED", row!!.stage, "任务已结束但最终状态未确认；核对容器ID后再操作") }
                        }
                    }
                    service()
                }
                job.start()
            } else if (createTaskStore.getOrNull(taskId)?.state == CreateTaskStore.QUEUED) {
                createTaskStore.update(taskId, "CANCELLED", "cancelled", "引擎开始关闭；任务未启动clone")
            }
            Unit
        }
        runCatching { service() }
        return taskId
    }

    fun containerCreateTask(taskId: String): CreateTask? = createTaskStore.getOrNull(taskId)

    suspend fun cancelContainerCreate(taskId: String) = withContext(Dispatchers.IO + NonCancellable) {
        val job = synchronized(createRegistryLock) {
            val row = createTaskStore.getOrNull(taskId) ?: throw IllegalArgumentException("创建任务不存在")
            if (row.state !in setOf("QUEUED", "RUNNING", "CANCELLING")) return@withContext
            val current = createJobs[taskId]
            if (current == null) {
                // A QUEUED task with no published worker can only be in the enqueue/register window.
                createTaskStore.update(taskId, "CANCELLED", "cancelled", "创建在启动前已取消，没有启动clone")
                return@withContext
            }
            if (current.isCompleted) return@withContext
            createTaskStore.update(taskId, "CANCELLING", row.stage, "正在取消并等待核心进程收尾")
            current.cancel(CancellationException("用户请求取消容器创建"))
            current
        }
        job.join()
        val row = createTaskStore.getOrNull(taskId) ?: return@withContext
        if (row.state in setOf("CANCELLING", "INTERRUPTED", "QUEUED", "RUNNING")) {
            val committed = runCatching { meta(row.containerId).getString("imageId") == row.imageId }.getOrDefault(false)
            val target = dir(row.containerId)
            val unresolved = Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                hasCreateStage(row.containerId) || !coreTargetIdle(createStage(row.containerId))
            synchronized(createRegistryLock) {
                val latest = createTaskStore.getOrNull(taskId)
                if (latest?.state in setOf("CANCELLING", "INTERRUPTED", "QUEUED", "RUNNING")) {
                    createTaskStore.update(taskId,
                        when { committed -> "SUCCEEDED"; unresolved -> "CLEANUP_PENDING"; else -> "CANCELLED" },
                        when { committed -> "committed"; unresolved -> "cleanup-pending"; else -> "cancelled" },
                        when { committed -> "取消到达前容器已提交，结果保留"; unresolved -> "取消已发出；目录状态待核对，请勿重复创建"; else -> "创建已取消并完成清理" })
                }
            }
        }
    }

    suspend fun create(imageId: String, name: String, cmd: List<String>? = null,
        env: Map<String, String> = emptyMap(), workdir: String? = null,
        ports: List<String>? = null, mounts: List<MountRequest> = emptyList()): String =
        createWithId(id(), imageId, name, cmd, env, workdir, ports, mounts) {}

    private suspend fun createWithId(operationId: String, imageId: String, name: String, cmd: List<String>?,
        env: Map<String, String>, workdir: String?, ports: List<String>?, mounts: List<MountRequest>, onStage: (String) -> Unit): String = withContext(Dispatchers.IO) {
        require(name.isNotBlank()); MountRules.validate(mounts)
        val normalizedPorts = ports?.let { ConfigEdits.ports(it.joinToString(" ")) }
        val operationStarted = System.nanoTime()
        var stage = "waiting-image-lock"
        var committed = false
        onStage(stage)
        task("[container-create $operationId] stage=$stage")
        lock("image-$imageId").withLock {
            task("[container-create $operationId] stage=image-lock-acquired elapsedMs=${(System.nanoTime() - operationStarted) / 1_000_000}")
            requireStageAvailable(operationId)
            try {
                val cfg = config(imageDir(imageId))
                RuntimeRules.environment(strings(cfg.optJSONArray("env")), env)
                RuntimeRules.workdir(cfg.optString("workingDir"), workdir ?: "")
                val cloneTarget = createStage(operationId)
                stage = "clone"
                onStage(stage)
                task("[container-create $operationId] stage=$stage started")
                val cloneStarted = System.nanoTime()
                core(listOf("clone", imageDir(imageId).canonicalPath, cloneTarget.canonicalPath),
                    namespaceTargets = listOf(imageDir(imageId).canonicalPath))
                check(unreapedCores.none { coreTargets[it] == cloneTarget.canonicalPath }) { "clone核心进程/IO尚未settled；保留路径并等待收尾" }
                task("[container-create $operationId] stage=clone completed elapsedMs=${(System.nanoTime() - cloneStarted) / 1_000_000}")
                volumeMutex.withLock {
                    stage = "mount-initialization"
                    onStage(stage)
                    task("[container-create $operationId] stage=$stage started")
                    val prepared = volumeStore.prepare(mounts, imageDir(imageId), name)
                    try {
                        val m = JSONObject().put("schemaVersion", 3).put("name", name).put("imageId", imageId)
                            .put("env", JSONObject(env)).put("workdir", workdir ?: "").put("mounts", volumeStore.json(prepared.mounts))
                        if (cmd != null) m.put("cmd", JSONArray(cmd))
                        if (normalizedPorts != null) m.put("portsOverride", JSONArray(normalizedPorts))
                        currentCoroutineContext().ensureActive()
                        withContext(NonCancellable) {
                            inventory.withLock {
                                publishStage(operationId, m)
                                // A concurrent refresh may publish this metadata after this lock is released.
                                committed = true
                                refresh()
                            }
                        }
                        stage = "committed"
                        onStage(stage)
                        task("[container-create $operationId] stage=$stage elapsedMs=${(System.nanoTime() - operationStarted) / 1_000_000}")
                    } catch (e: Exception) {
                        if (!committed) withContext(NonCancellable) {
                            var cleanupFailure: Throwable? = null
                            runCatching { SafeFiles.deleteTree(cloneTarget) }.onFailure { cleanupFailure = it }
                            runCatching { volumeStore.rollback(prepared.created) }.onFailure {
                                if (cleanupFailure == null) cleanupFailure = it else cleanupFailure!!.addSuppressed(it)
                            }
                            cleanupFailure?.let(e::addSuppressed)
                        }
                        throw e
                    }
                }
                operationId
            } catch (e: Exception) {
                if (!committed) {
                    val cleanup = cleanupCancelledCreate(operationId)
                    if (cleanup != null) e.addSuppressed(cleanup)
                }
                task("[container-create $operationId] stage=$stage ${if (committed) "committed-result-preserved" else "failed"} elapsedMs=${(System.nanoTime() - operationStarted) / 1_000_000}: ${e.javaClass.simpleName}")
                throw e
            }
        }
    }
    // Two-container operations always acquire IDs in lexical order. Neither an image
    // operation nor a volume operation acquires container locks in the other direction.
    private suspend fun <T> withContainerLocks(a: String, b: String, action: suspend () -> T): T {
        valid(a); valid(b); require(a != b) { "升级来源不能是候选自身" }
        val ordered = listOf(a, b).sorted()
        return lock(ordered[0]).withLock { lock(ordered[1]).withLock { action() } }
    }
    private fun coreTargetIdle(file: File): Boolean {
        val path = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        return unreapedCores.none { process ->
            val targets = listOfNotNull(coreTargets[process]) + coreNamespaceTargets[process].orEmpty()
            targets.any { target -> target == path || target.startsWith("$path/") || path.startsWith("$target/") }
        }
    }
    private fun requireCoreTargetIdle(file: File) {
        val path = file.canonicalPath
        require(unreapedCores.none { process ->
            val targets = listOfNotNull(coreTargets[process]) + coreNamespaceTargets[process].orEmpty()
            targets.any { it == path || it.startsWith("$path/") || path.startsWith("$it/") }
        }) { "该对象仍有核心进程或IO未收尾，不能修改或删除" }
    }
    private fun requireContainer(id: String) {
        require(containers.value.any { it.id == id } && File(dir(id), "meta.json").isFile) { "容器 $id 不存在，可能已被手动删除" }
    }
    private fun upgradeOverrides(old: JSONObject, oldId: String, imageId: String): JSONObject {
        // Copy overrides, NOT effective image defaults or rootfs modifications. Legacy
        // implicit /data must become an explicit reference to the OLD container's volume.
        return JSONObject(old.toString()).put("schemaVersion", 3).put("name", old.getString("name"))
            .put("imageId", imageId).put("workdir", old.optString("workdir"))
            .put("mounts", JSONArray()).put("upgradeOriginalName", old.getString("name"))
            .put("upgradeFromId", oldId).put("upgradeStatus", "prepared").put("upgradeDataReady", false).apply {
                remove("supersededById"); remove("exitCode"); remove("upgradeError"); remove("upgradeRestoreRequired")
                if (old.isNull("cmd")) remove("cmd")
                if (old.isNull("portsOverride")) remove("portsOverride")
            }
    }
    // Both container locks must be held. Publish relationships only after both saves.
    // If a save fails, try restoring the first file; never return success on partial IO.
    private suspend fun commitUpgradeMetadata(oldId: String, old: JSONObject, candidateId: String, candidate: JSONObject) {
        volumeMutex.withLock {
            inventory.withLock {
                val previousCandidate = meta(candidateId)
                var candidateSaved = false
                try {
                    save(File(dir(candidateId), "meta.json"), candidate); candidateSaved = true
                    save(File(dir(oldId), "meta.json"), old)
                } catch (e: Exception) {
                    if (candidateSaved) runCatching { save(File(dir(candidateId), "meta.json"), previousCandidate) }
                        .onFailure { e.addSuppressed(it); task("[upgrade metadata restore] ${it.message}", scopeId = candidateId) }
                    throw e
                } finally { refresh() }
            }
        }
    }
    private suspend fun markUpgradeFailure(candidateId: String, failure: String) {
        volumeMutex.withLock {
            runCatching {
                save(File(dir(candidateId), "meta.json"), meta(candidateId).put("upgradeStatus", "failed").put("upgradeError", failure))
            }.onFailure { task("[upgrade metadata] ${it.message}", scopeId = candidateId) }
            inventory.withLock { refresh() }
        }
        state(candidateId, Status.ERROR, containers.value.find { it.id == candidateId }?.exitCode, failure)
        warnLog(candidateId, "[upgrade failed] $failure")
    }
    private suspend fun checkUpgradeStartup(id: String) {
        // This bounded observation detects immediate exit, NOT application readiness.
        check(processes[id]?.isAlive == true) { "升级候选进程立即退出" }
        delay(250)
        check(processes[id]?.isAlive == true) { "升级候选进程立即退出" }
    }

    private fun loadUpgradeTasks(): List<UpgradeTask> = upgradeRoot.listFiles().orEmpty().filter { it.extension == "json" }.mapNotNull { file ->
        runCatching {
            val j = JSONObject(file.readText()); val id = j.getString("id"); valid(id)
            require(file.name == "$id.json")
            val oldState = j.getString("state"); val interrupted = oldState !in listOf("DONE", "FAILED")
            UpgradeTask(id, j.getString("containerId"), if (interrupted) "FAILED" else oldState,
                if (interrupted) "上次升级中断；请检查备份与候选，不自动续跑" else j.optString("message"),
                j.optString("reference").takeIf { it.isNotBlank() }, j.optString("imageId").takeIf { it.isNotBlank() },
                j.optString("candidateId").takeIf { it.isNotBlank() }, j.optLong("createdAt"), j.optLong("updatedAt"))
        }.getOrNull()
    }.sortedByDescending { it.createdAt }
    private fun putUpgrade(task: UpgradeTask) = synchronized(upgradeRows) {
        val j = JSONObject().put("id", task.id).put("containerId", task.containerId).put("state", task.state)
            .put("message", task.message).put("reference", task.reference ?: "").put("imageId", task.imageId ?: "")
            .put("candidateId", task.candidateId ?: "").put("createdAt", task.createdAt).put("updatedAt", task.updatedAt)
        runCatching { atomicJson(File(upgradeRoot, "${task.id}.json"), j) }.onFailure { this@Engine.task("[upgrade task metadata] ${it.message}") }
        upgradeRows.value = if (upgradeRows.value.any { it.id == task.id }) upgradeRows.value.map { if (it.id == task.id) task else it }
            else listOf(task) + upgradeRows.value
    }
    private fun upgradePhase(id: String, state: String, message: String, candidateId: String? = null, imageId: String? = null, reference: String? = null) {
        synchronized(upgradeRows) {
            val old = upgradeRows.value.first { it.id == id }
            putUpgrade(old.copy(state = state, message = JournalStore.sanitize(message), candidateId = candidateId ?: old.candidateId,
                imageId = imageId ?: old.imageId, reference = reference ?: old.reference, updatedAt = System.currentTimeMillis()))
        }
        service()
    }
    /** Forget one terminal task record, without removing any upgrade resources. */
    suspend fun deleteUpgradeTask(id: String) = withContext(Dispatchers.IO) {
        valid(id)
        synchronized(upgradeRows) {
            val record = upgradeRows.value.firstOrNull { it.id == id } ?: error("升级任务不存在或已删除")
            UpgradeTaskStore(upgradeRoot).remove(record, active = upgradeRuns.values.any { it.id == id })
            upgradeRows.value = upgradeRows.value.filterNot { it.id == id }
        }
    }
    private fun startUpgrade(id: String, ack: Boolean, reference: String?, imageId: String?): UpgradeRun {
        require(ack) { "请先确认本地停止后复制的数据风险；外部服务与未挂载数据不保证" }; valid(id)
        require(reference == null || reference.isNotBlank()); require(reference == null || imageId == null) { "标签与本地镜像不能同时选择" }
        imageId?.let { valid(it) }; check(scope.isActive) { "引擎已经关闭" }
        val run = UpgradeRun(this.id(), id)
        run.job = scope.async(start = CoroutineStart.LAZY) {
            transferActivity {
                try {
                    val result = performUpgrade(run, reference?.trim(), imageId)
                    upgradePhase(run.id, "DONE", if (result == id) "摘要相同，保留旧容器" else "升级完成；本地旧数据副本保留", result)
                    result
                } catch (e: Exception) {
                    withContext(NonCancellable) { upgradePhase(run.id, "FAILED", e.message ?: "升级失败") }
                    throw e
                }
            }
        }
        if (upgradeRuns.putIfAbsent(id, run) != null) { run.job.cancel(); error("该容器已有排队或运行中的升级") }
        run.job.invokeOnCompletion { cause ->
            synchronized(upgradeRows) {
                if (cause != null && upgradeRows.value.any { it.id == run.id && it.state !in listOf("DONE", "FAILED") })
                    upgradePhase(run.id, "FAILED", cause.message ?: "升级任务已停止")
                upgradeRuns.remove(id, run)
            }
        }
        synchronized(upgradeRows) {
            val now = maxOf(System.currentTimeMillis(), (upgradeRows.value.maxOfOrNull { it.createdAt } ?: 0) + 1)
            putUpgrade(UpgradeTask(run.id, id, "QUEUE", "升级已排队", reference, imageId, createdAt = now))
        }
        service()
        if (!run.job.start() && run.job.isCancelled) upgradePhase(run.id, "FAILED", "升级任务已取消")
        return run
    }
    fun enqueueUpgrade(id: String, acknowledgedDataRisk: Boolean, reference: String? = null, imageId: String? = null): String =
        startUpgrade(id, acknowledgedDataRisk, reference, imageId).id
    suspend fun upgradeContainer(id: String, acknowledgedDataRisk: Boolean, reference: String? = null, imageId: String? = null): String = withContext(Dispatchers.IO) {
        val run = startUpgrade(id, acknowledgedDataRisk, reference, imageId)
        try { run.job.await() }
        catch (e: CancellationException) { withContext(NonCancellable) { run.job.cancel(); check(withTimeoutOrNull(5000) { run.job.join(); true } == true) { "升级仍在收尾，请检查任务状态" } }; throw e }
    }
    private fun latestReference(source: String): String {
        val repo = source.substringBefore('@').let { if (it.lastIndexOf(':') > it.lastIndexOf('/')) it.substringBeforeLast(':') else it }
        return "$repo:latest"
    }
    private fun sourceKey(mount: VolumeMount): String = if (mount.sourceKind == MountSource.VOLUME) "volume:${mount.sourceId}" else "workspace:${mount.sourcePath}"
    private fun isContainerActive(id: String) = processes[id]?.isAlive == true || sessions[id]?.any { it.isAlive } == true
    private suspend fun performUpgrade(run: UpgradeRun, reference: String?, imageId: String?): String = withContext(Dispatchers.IO) {
        val id = run.containerId
        val sourceReference = lock(id).withLock {
            requireContainer(id)
            require(meta(id).optString("supersededById").isBlank()) { "旧容器已经被替代，请升级当前候选或先回滚" }
            require(!meta(id).optBoolean("upgradeRestoreRequired") && (!meta(id).has("upgradeDataReady") || meta(id).optBoolean("upgradeDataReady"))) { "该对象的数据备份未确认，不能再次升级" }
            config(dir(id)).getString("image")
        }
        val selectedRef = reference ?: latestReference(sourceReference)
        if (imageId == null) upgradePhase(run.id, "DOWNLOADING", "正在获取新镜像；旧容器仍可操作", reference = selectedRef)
        val newImageId = imageId ?: pull(selectedRef)
        val candidateId = this@Engine.id()
        upgradePhase(run.id, "PREPARING", "准备独立新 rootfs", candidateId, newImageId)
        withContainerLocks(id, candidateId) {
            requireContainer(id)
            val old = meta(id); val oldConfig = config(dir(id))
            require(old.optString("supersededById").isBlank()) { "下载期间旧容器已经被另一次升级替代" }
            require(oldConfig.getString("image") == sourceReference) { "下载期间来源镜像配置改变，请重新升级" }
            lock("image-$newImageId").withLock {
                val newConfig = config(imageDir(newImageId))
                require(newConfig.getString("platform") == "linux/arm64" && newConfig.optString("digest").isNotBlank() && Files.isDirectory(File(imageDir(newImageId), "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS)) { "目标不是已提交的 ARM64 镜像" }
                val digest = oldConfig.optString("digest")
                if (digest.isNotBlank() && digest == newConfig.optString("digest")) {
                    task("升级镜像摘要相同，保留旧容器；重复镜像可手动清理", scopeId = id)
                    return@withLock id
                }
                val next = upgradeOverrides(old, id, newImageId)
                val overrides = linkedMapOf<String, String>()
                val environment = next.optJSONObject("env") ?: JSONObject(); next.put("env", environment)
                environment.keys().forEach { key -> overrides[key] = environment.getString(key) }
                RuntimeRules.environment(strings(newConfig.optJSONArray("env")), overrides)
                RuntimeRules.workdir(newConfig.optString("workingDir"), next.optString("workdir"))
                RuntimeRules.command(strings(newConfig.optJSONArray("entrypoint")), strings(newConfig.optJSONArray("cmd")),
                    if (next.has("cmd")) strings(next.getJSONArray("cmd")) else null).let { command ->
                    require(command.isNotEmpty() && command.none { it.contains('\u0000') }) { "新镜像没有有效启动命令" }
                }
                val stage = createStage(candidateId)
                var cloneAttempted = false
                var published = false
                var registered = false
                // Only the successful atomic move establishes ownership of the public path.
                suspend fun publishCandidate() {
                    check(coreTargetIdle(stage)) { "升级克隆仍在收尾，保留暂存目录" }
                    check(Files.isDirectory(File(stage, "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS) &&
                        config(stage).getString("digest") == newConfig.getString("digest")) { "升级克隆不完整" }
                    inventory.withLock {
                        publishStage(candidateId, next)
                        published = true
                        refresh()
                        requireContainer(candidateId)
                        registered = true
                    }
                }
                var stoppedOld = false
                var wasRunning = false
                var dataTouched = false
                var dataPrepared = false
                var copies: VolumeStore.UpgradeCopies? = null
                val suffix = ".backup-${System.currentTimeMillis()}-${candidateId.take(8)}"
                try {
                    requireStageAvailable(candidateId)
                    cloneAttempted = true
                    core(listOf("clone", imageDir(newImageId).canonicalPath, stage.absolutePath),
                        namespaceTargets = listOf(imageDir(newImageId).canonicalPath))
                    volumeMutex.withLock {
                        publishCandidate()
                        val plan = volumeStore.UpgradeCopies(id, containerRoot, suffix)
                        runtimeMountMutex.withLock {
                            plan.preflight(::isContainerActive)
                            val keys = plan.mounts.map(::sourceKey) + plan.mounts.filter { it.sourceKind == MountSource.WORKSPACE }.map { "workspace:${it.sourcePath}$suffix" }
                            require(keys.all { reservedSources[it].let { owner -> owner == null || owner == id } }) { "来源正在被另一升级复制" }
                            keys.forEach { reservedSources[it] = id }
                        }
                        copies = plan
                    }
                    wasRunning = processes[id]?.isAlive == true
                    if (processes[id] != null || !sessions[id].isNullOrEmpty()) { stoppedOld = true; stopLocked(id) }
                    upgradePhase(run.id, "COPYING", "旧来源已停止，创建本地独立数据副本")
                    volumeMutex.withLock {
                        val plan = volumeStore.UpgradeCopies(id, containerRoot, suffix); copies = plan
                        runtimeMountMutex.withLock { plan.preflight(::isContainerActive) }
                        dataTouched = true
                        plan.copy { inventory.withLock { refresh() } }
                        check(plan.complete) { "数据副本未完成" }; dataPrepared = true
                        next.put("mounts", volumeStore.json(plan.candidateMounts())).put("upgradeDataReady", true).put("upgradeBackupSuffix", suffix)
                        save(File(dir(candidateId), "meta.json"), next)
                        inventory.withLock { refresh() }; requireContainer(candidateId); registered = true
                    }
                    upgradePhase(run.id, "SWITCHING", "切换到新候选，旧数据备份保留")
                    if (wasRunning) { startLocked(candidateId, allowDataReservation = true); checkUpgradeStartup(candidateId) }
                    val candidate = meta(candidateId).put("upgradeStatus", if (wasRunning) "active" else "ready")
                    commitUpgradeMetadata(id, meta(id).put("supersededById", candidateId), candidateId, candidate)
                    task("升级候选已就绪；本地旧数据副本与旧镜像保留", scopeId = candidateId)
                    candidateId
                } catch (e: Exception) {
                    withContext(NonCancellable) {
                        var candidateStopped = true
                        if (registered) runCatching { stopLocked(candidateId) }.onFailure { e.addSuppressed(it); candidateStopped = false }
                        if (dataTouched && candidateStopped) {
                            runCatching { volumeMutex.withLock { copies?.restore(); inventory.withLock { refresh() } } }
                                .onFailure { e.addSuppressed(it); task("[upgrade backup restore] ${it.message}", scopeId = id) }
                        }
                        val safeOld = copies?.safeToRestart != false && candidateStopped
                        if (!safeOld) {
                            if (copies?.safeToRestart == false) runCatching { save(File(dir(id), "meta.json"), meta(id).put("upgradeRestoreRequired", true)) }.onFailure { e.addSuppressed(it) }
                            state(id, Status.ERROR, error = "备份或候选停止尚未恢复，旧容器没有自动启动")
                        }
                        next.put("mounts", volumeStore.json(copies?.candidateMounts().orEmpty()))
                            .put("upgradeDataReady", dataPrepared).put("name", old.getString("name") + ".failed-" + candidateId.take(8))
                            .put("upgradeStatus", "failed").put("upgradeError", e.message ?: "升级失败")
                        if (published || (cloneAttempted && Files.isDirectory(stage.toPath(), LinkOption.NOFOLLOW_LINKS))) {
                            runCatching {
                                volumeMutex.withLock {
                                    if (!published) {
                                        // A complete clone may survive a core error. Publish it only as failed.
                                        publishCandidate()
                                    } else {
                                        val file = File(dir(candidateId), "meta.json")
                                        runCatching { save(file, next) }.getOrElse { recoverySave(file, next) }
                                        inventory.withLock { refresh() }
                                        registered = containers.value.any { it.id == candidateId }
                                    }
                                }
                            }.onFailure { e.addSuppressed(it); task("[upgrade candidate registration] ${it.message}", scopeId = candidateId) }
                        }
                        if (registered) markUpgradeFailure(candidateId, e.message ?: "升级失败")
                        if (stoppedOld && wasRunning && safeOld) runCatching { startLocked(id, allowDataReservation = true) }
                            .onFailure { e.addSuppressed(it); task("[upgrade old restore failed] ${it.message}", scopeId = id) }
                        task("[upgrade failed] 候选 $candidateId；旧数据未删除；${e.message}", scopeId = id)
                    }
                    if (e is CancellationException) throw e
                    throw IllegalStateException("升级失败，候选 $candidateId 保留（若已创建）；旧数据未删除，请检查备份/进程状态", e)
                } finally {
                    withContext(NonCancellable) { runtimeMountMutex.withLock { reservedSources.entries.removeIf { it.value == id } } }
                }
            }
        }
    }

    /** Explicit process switch only; this never restores shared volume/database contents. */
    suspend fun rollbackUpgrade(candidateId: String): String = withContext(Dispatchers.IO) {
        valid(candidateId)
        val oldId = lock(candidateId).withLock {
            requireContainer(candidateId)
            meta(candidateId).optString("upgradeFromId").also { require(it.isNotBlank()) { "容器不是升级候选" }; valid(it) }
        }
        withContainerLocks(oldId, candidateId) {
            requireContainer(candidateId); requireContainer(oldId)
            val candidate = meta(candidateId); val old = meta(oldId)
            require(candidate.optString("upgradeFromId") == oldId) { "升级来源关系已改变" }
            require(candidate.optString("supersededById").isBlank()) { "候选已经被后续升级替代，请先回滚后续升级" }
            require(old.optString("supersededById").let { it.isBlank() || it == candidateId }) { "旧容器已被其他候选替代" }
            // Validate all old bindings AND runtime command before interrupting a
            // healthy candidate. Existing metadata alone is not proof of a backup.
            volumeMutex.withLock {
                require(!old.optBoolean("upgradeRestoreRequired") && (!old.has("upgradeDataReady") || old.optBoolean("upgradeDataReady"))) { "旧数据恢复尚未确认，保持候选运行" }
                volumeStore.readMounts(old, oldId).forEach { volumeStore.source(it) }; argv(oldId)
            }
            try {
                // Validate source exists BEFORE stopping the candidate. Source removal
                // cannot race now. Never use public stop/start while holding these locks.
                stopLocked(candidateId)
                if (processes[oldId]?.isAlive != true) {
                    if (processes[oldId] != null || !sessions[oldId].isNullOrEmpty()) stopLocked(oldId)
                    startLocked(oldId, allowSuperseded = true)
                    checkUpgradeStartup(oldId)
                }
                val restored = meta(oldId).apply {
                    if (optString("supersededById") == candidateId) remove("supersededById")
                    optString("upgradeOriginalName").takeIf { it.isNotBlank() }?.let { put("name", it) }
                }
                val retired = meta(candidateId).put("upgradeStatus", "rolled_back").apply {
                    remove("upgradeError"); put("name", optString("upgradeOriginalName", getString("name")) + ".retired-" + candidateId.take(8))
                }
                commitUpgradeMetadata(oldId, restored, candidateId, retired)
                state(candidateId, Status.STOPPED, containers.value.find { it.id == candidateId }?.exitCode)
                task("已显式切回旧容器；共享数据卷/数据库内容没有回退", scopeId = oldId)
                oldId
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    markUpgradeFailure(candidateId, "回滚未完成：${e.message}")
                    task("[rollback failed] ${e.message}", scopeId = oldId)
                }
                throw e
            }
        }
    }

    private fun argv(id: String, override: List<String>? = null): Pair<List<String>, Map<String, String>> {
        val d = dir(id); val c = config(d); val m = meta(id)
        val overrides = linkedMapOf<String, String>()
        m.optJSONObject("env")?.let { j -> j.keys().forEach { key -> overrides[key] = j.getString(key) } }
        val env = RuntimeRules.environment(strings(c.optJSONArray("env")), overrides)
        val command = override ?: RuntimeRules.command(strings(c.optJSONArray("entrypoint")), strings(c.optJSONArray("cmd")),
            if (m.has("cmd")) strings(m.getJSONArray("cmd")) else null)
        require(command.isNotEmpty() && command.all { !it.contains('\u0000') }) { "Image has no valid command" }
        val cwd = RuntimeRules.workdir(c.optString("workingDir"), m.optString("workdir"))
        val runtime = File(home, "runtime/$id").apply { mkdirs() }
        val dns = File(runtime, "resolv.conf").apply { writeText("nameserver 223.5.5.5\nnameserver 8.8.8.8\n") }
        val binds = volumeStore.readMounts(m, id).flatMap { mount -> listOf("-b", "${volumeStore.source(mount).canonicalPath}:${mount.target}") }
        val args = listOf(File(native, "libproot.so").path, "--link2symlink", "-0", "--kill-on-exit", "-r", File(d, "rootfs").canonicalPath,
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "${dns.path}:/etc/resolv.conf") + binds + listOf("-w", cwd) + command
        return args to env
    }
    private fun appendLog(id: String, bytes: ByteArray, n: Int) {
        val f = File(dir(id), "container.log")
        synchronized(f.path.intern()) {
            if (f.length() + n > 1048576) f.writeBytes(if (f.exists()) f.readBytes().takeLast(524288).toByteArray() else byteArrayOf())
            f.appendBytes(bytes.copyOf(n))
        }
    }
    private fun log(id: String, text: String) { val b = (text + "\n").toByteArray(); appendLog(id, b, b.size) }
    private fun warnLog(id: String, text: String): String? = runCatching<String?> { log(id, text); null }.getOrElse {
        task("[log $id] ${it.message}"); "Log write failed: ${it.message}"
    }
    private fun launchRuntime(id: String, args: List<String>, env: Map<String, String>): Process {
        if (!useRuntimeSupervisor) return launch(builder(args, env))
        return runtimeControls.launch(id) { control ->
            launch(builder(listOf(File(native, "libcore.so").path, "process-run", control.path, "--") + args, env))
        }
    }

    internal fun usageSupervisors(id: String): Map<Process, Int> {
        val main = processes[id]?.takeIf { it.isAlive } ?: return emptyMap()
        return runtimeControls.supervisors(listOf(main) + sessions[id].orEmpty())
    }

    private fun requestRuntimeStop(p: Process) = runtimeControls.stop(p)
    private fun releaseRuntime(p: Process) {
        ioClosers.remove(p)
        terminationLocks.remove(p)
        runtimeControls.release(p)
    }
    private fun remaining(deadline: Long): Long = ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(1)
    private suspend fun closeProcessIo(p: Process) {
        val closing = ioClosers.computeIfAbsent(p) {
            scope.async(Dispatchers.IO) {
                runInterruptible {
                    // Close raw process streams, not a BufferedReader monitor that
                    // may be held by the blocked reader on another thread.
                    runCatching { p.inputStream.close() }
                    runCatching { p.errorStream.close() }
                    runCatching { p.outputStream.close() }
                }
            }
        }
        check(withTimeoutOrNull(400) { closing.join(); true } == true) { "关闭进程IO未完成" }
    }
    private suspend fun drainReader(p: Process, reader: Job?, eofWaitMs: Long = 150) {
        if (reader == null) return
        if (withTimeoutOrNull(eofWaitMs) { reader.join(); true } != true) {
            closeProcessIo(p)
            // Closing a held descriptor can itself deliver EOF. Preserve the pending
            // exec result before resorting to cancellation of a stuck reader.
            if (withTimeoutOrNull(150) { reader.join(); true } == true) return
            reader.cancel()
            check(withTimeoutOrNull(450) { reader.join(); true } == true) { "进程已结束，但读取IO尚未收尾" }
        }
    }
    private suspend fun drainCore(p: Process) { drainReader(p, coreReaders[p]) }
    private suspend fun drain(p: Process) {
        readers[p]?.let { reader -> drainReader(p, reader); readers.remove(p, reader) }
    }
    private suspend fun closeSessions(id: String, deadline: Long = System.nanoTime() + 4_000_000_000L) {
        val snapshot = sessions[id]?.toList().orEmpty()
        snapshot.forEach { requestRuntimeStop(it) }
        val failures = supervisorScope {
            snapshot.map { p -> async {
                runCatching {
                    withTimeout(remaining(deadline)) {
                        val terminal = terminalRuns.values.firstOrNull { it.process === p }
                        if (terminal != null) finishTerminal(terminal, requested = true, deadline = deadline)
                        else {
                            terminate(p, deadline); drainReader(p, execReaders[p]); closeProcessIo(p)
                            sessions[id]?.remove(p); execReaders.remove(p); releaseRuntime(p)
                        }
                    }
                }.exceptionOrNull()
            } }.awaitAll().filterNotNull()
        }
        sessions[id]?.let { if (it.isEmpty()) sessions.remove(id, it) }
        failures.firstOrNull()?.let { failure -> failures.drop(1).forEach { failure.addSuppressed(it) }; throw failure }
    }
    private suspend fun settleExit(id: String, p: Process, code: Int, message: String) {
        // Caller holds the container lock. Remove only the matching generation.
        if (processes[id] !== p) return
        var warning = warnLog(id, message)
        try { closeSessions(id) }
        catch (e: Exception) {
            task("[exec cleanup $id] ${e.message}")
            state(id, Status.ERROR, code, "退出清理未完成：${e.message}"); service()
            return // Keep this generation registered: no new main may hide live execs.
        }
        if (!processes.remove(id, p)) return
        releaseRuntime(p)
        try { save(File(dir(id), "meta.json"), meta(id).put("exitCode", code)) }
        catch (e: Exception) { task("[metadata $id] ${e.message}"); warning = "Metadata write failed: ${e.message}" }
        state(id, Status.STOPPED, code, warning)
        if (!requestedStops.remove(p)) scheduleAutomaticRestart(id, code)
        service()
    }
    private suspend fun startLocked(id: String, allowSuperseded: Boolean = false, allowDataReservation: Boolean = false) {
        var starting = false
        try { runtimeMountMutex.withLock {
        require(processes[id] == null && sessions[id].isNullOrEmpty()) { "Already running or exit cleanup pending" }
        require(containers.value.any { it.id == id }) { "Container missing" }
        val saved = meta(id)
        require(!saved.optBoolean("upgradeRestoreRequired")) { "升级备份恢复尚未确认，不能启动" }
        require(!saved.has("upgradeDataReady") || saved.optBoolean("upgradeDataReady")) { "候选数据副本未完成，不能启动隐藏旧数据的候选" }
        require(saved.optString("upgradeFromId").let { it.isBlank() || !isContainerActive(it) }) { "旧容器仍在运行，请先停止旧容器再启动候选" }
        require(allowDataReservation || volumeStore.readMounts(saved, id).all { mount ->
            val key = sourceKey(mount)
            reservedSources.keys.none { reserved -> reserved == key || (key.startsWith("workspace:") && reserved.startsWith("workspace:") &&
                (mount.sourcePath == "." || reserved.removePrefix("workspace:") == "." || key.startsWith("$reserved/") || reserved.startsWith("$key/"))) }
        }) { "数据来源正在升级备份，请等待完成" }
        require(allowSuperseded || saved.optString("supersededById").isBlank()) {
            "容器已被升级替代，请使用显式回滚后再启动"
        }
        starting = true
        state(id, Status.STARTING)
            val (a, e) = argv(id)
            synchronized(this) { activeTasks++ }
            val p = try { service(strict = true); launchRuntime(id, a, e) }
            finally { synchronized(this) { activeTasks-- } }
            processes[id] = p
            warnLog(id, "[start]")
            state(id, Status.RUNNING)
            currentCoroutineContext().ensureActive()
            readers[p] = scope.launch {
                try {
                    runInterruptible {
                        p.inputStream.use { stream ->
                            drainRuntimeOutput(stream, { bytes, count -> appendLog(id, bytes, count) }) {
                                task("[log $id] Container log unavailable, output will be discarded")
                            }
                        }
                    }
                }
                catch (e: Exception) { task("[log reader $id] ${e.message}") }
            }
            exitJobs[p] = scope.launch {
                try {
                    val exit = awaitProcessExit(p)
                    try { drain(p) }
                    catch (e: Exception) {
                        lock(id).withLock { if (processes[id] === p) state(id, Status.ERROR, exit, "读取清理未完成：${e.message}") }
                        return@launch
                    }
                    lock(id).withLock { settleExit(id, p, exit, "[exit $exit]") }
                } finally { exitJobs.remove(p) }
            }
            service()
        } } catch (e: Exception) {
            if (!starting) throw e
            // The shared mount lock has been released before any potentially
            // slow process/reader cleanup. The caller still owns this container.
            withContext(NonCancellable) {
                processes[id]?.let { p ->
                    runCatching { terminate(p); drain(p); closeProcessIo(p) }
                        .onFailure { e.addSuppressed(it); task("[start cleanup $id] ${it.message}") }
                    if (!p.isAlive && readers[p]?.isCompleted != false && ioClosers[p]?.isCompleted != false && processes.remove(id, p)) releaseRuntime(p)
                }
                runCatching { closeSessions(id) }.onFailure { e.addSuppressed(it) }
                state(id, Status.ERROR, error = e.message); service()
            }
            throw e
        }
    }
    suspend fun start(id: String) = withContext(Dispatchers.IO) {
        lock(id).withLock { cancelAutomaticRestart(id); startLocked(id) }
    }
    private suspend fun terminate(p: Process, deadline: Long = System.nanoTime() + 2_500_000_000L) {
        check(withTimeoutOrNull(remaining(deadline)) {
            terminationLocks.computeIfAbsent(p) { Mutex() }.withLock {
                val request = requestRuntimeStop(p)
                if (request != null) {
                    // Never destroy the supervisor: its exit is the kernel-backed
                    // confirmation that its complete descendant tree was reaped.
                    request.await()
                    while (p.isAlive) delay(10)
                } else {
                    // Core operations and controlled JVM fixtures retain the old
                    // bounded Process fallback. No real runtime takes this path.
                    suspend fun signal(force: Boolean) {
                        val sending = scope.async(Dispatchers.IO) { runInterruptible { if (force) p.destroyForcibly() else p.destroy(); Unit } }
                        if (withTimeoutOrNull(250) { sending.await(); true } != true) sending.cancel()
                    }
                    suspend fun exitedWithin(ms: Long): Boolean {
                        val end = minOf(deadline, System.nanoTime() + ms * 1_000_000L)
                        while (p.isAlive && System.nanoTime() < end) delay(10)
                        return !p.isAlive
                    }
                    if (p.isAlive) {
                        signal(false)
                        if (!exitedWithin(200)) { signal(true); exitedWithin(600) }
                    }
                }
                check(!p.isAlive) { "进程强制停止未确认；不会报告已停止或删除" }
                p.exitValue()
            }
            true
        } == true) { "进程树停止/回收未确认；保留运行归属，可重试停止" }
    }
    private suspend fun stopLocked(id: String) = withContext(NonCancellable) {
        cancelAutomaticRestart(id)
        val p = processes[id]
        // Keep the stop intent through timeouts. A later exit callback for this exact
        // process must not treat its non-zero exit as a new failure.
        if (p != null) requestedStops.add(p)
        val deadline = System.nanoTime() + 4_000_000_000L
        // Publish stop to the WHOLE generation before waiting for any one of its
        // main/exec/PTY processes. N sessions share one deadline, not N timeouts.
        (listOfNotNull(p) + sessions[id].orEmpty()).forEach { requestRuntimeStop(it) }
        state(id, Status.STOPPING)
        val failures = supervisorScope {
            listOf(async { runCatching { closeSessions(id, deadline) }.exceptionOrNull() }, async {
                runCatching { if (p != null) withTimeout(remaining(deadline)) { terminate(p, deadline); drain(p); closeProcessIo(p) } }.exceptionOrNull()
            }).awaitAll().filterNotNull()
        }
        val stopFailure = failures.firstOrNull()
        if (stopFailure != null) {
            failures.drop(1).forEach { stopFailure.addSuppressed(it) }
            state(id, Status.ERROR, error = "停止未完成：${stopFailure.message}"); service()
            throw stopFailure
        }
        if (p != null) {
            settleExit(id, p, p.exitValue(), "[stopped ${p.exitValue()}]")
        } else {
            state(id, Status.STOPPED, containers.value.find { it.id == id }?.exitCode)
            service()
        }
    }
    suspend fun stop(id: String) = withContext(Dispatchers.IO) {
        lock(id).withLock { stopLocked(id) }
    }
    suspend fun restart(id: String) = withContext(Dispatchers.IO) {
        lock(id).withLock { stopLocked(id); startLocked(id) }
    }
    // Persist the intent on the retained source before retiring its candidate. A
    // same-parent rename is the commit point. Recovery never starts a process or
    // deletes a live container by inferring intent from a missing directory.
    private fun retiredCandidate(id: String) = File(containerRoot, ".retired-$id")
    private fun finishCandidateDelete(oldId: String, old: JSONObject, id: String) {
        valid(id)
        require(oldId != id && old.optString("supersededById") == id)
        val retired = retiredCandidate(id)
        if (Files.notExists(dir(id).toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (Files.exists(retired.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                check(Files.isDirectory(retired.toPath(), LinkOption.NOFOLLOW_LINKS))
                SafeFiles.deleteTree(retired)
            }
            check(Files.notExists(retired.toPath(), LinkOption.NOFOLLOW_LINKS))
            SafeFiles.deleteTree(File(home, "runtime/$id"))
            old.remove("supersededById")
        } else {
            // Interrupted before the rename. Keep both relationships intact.
            check(Files.notExists(retired.toPath(), LinkOption.NOFOLLOW_LINKS))
            check(meta(id).optString("upgradeFromId") == oldId)
        }
        old.remove("pendingCandidateDelete")
        recoverySave(File(dir(oldId), "meta.json"), old)
    }
    private fun recoverCandidateDeletes() {
        containerRoot.listFiles().orEmpty().filterNot { it.name.startsWith(".") }.forEach { source ->
            val old = runCatching { meta(source.name) }.getOrNull() ?: return@forEach
            val id = old.optString("pendingCandidateDelete").takeIf { it.isNotBlank() } ?: return@forEach
            runCatching { finishCandidateDelete(source.name, old, id) }
                .onFailure { task("升级容器删除尚未完成，请检查存储后重新打开应用", scopeId = source.name) }
        }
    }
    internal suspend fun previewDeletion(id: String) = withContext(Dispatchers.IO) {
        lock(id).withLock { volumeMutex.withLock {
            volumeStore.deletionPlan(containerRoot, id, configuredMounts(id))
        } }
    }

    private suspend fun removeContainerLocked(id: String, oldId: String? = null, cleanup: ContainerDeletion? = null) {
        requireContainer(id); requireCoreTargetIdle(dir(id))
        if (cleanup != null) {
            check(cleanup.owner == id && configuredMounts(id) == cleanup.mounts) { "挂载配置已变更，请重新确认删除" }
        }
        stopLocked(id)
        check(processes[id] == null && sessions[id].isNullOrEmpty()) { "Container cleanup pending" }
        volumeMutex.withLock {
            try {
                if (cleanup != null) {
                    check(volumeStore.deletionPlan(containerRoot, id, configuredMounts(id)) == cleanup) {
                        "挂载或引用已变更，请重新确认删除"
                    }
                    requireSourcesUnreserved(cleanup.removable.keys.toList())
                    cleanup.removable.keys.forEach { requireCoreTargetIdle(volumeStore.source(it)) }
                }
                val old = oldId?.takeUnless { Files.notExists(dir(it).toPath(), LinkOption.NOFOLLOW_LINKS) }?.let { meta(it) }
                if (oldId != null && old != null && old.optString("supersededById") == id) {
                    check(oldId != id && meta(id).optString("upgradeFromId") == oldId)
                    val retired = retiredCandidate(id)
                    check(Files.notExists(retired.toPath(), LinkOption.NOFOLLOW_LINKS)) { "上一次升级删除尚未完成" }
                    save(File(dir(oldId), "meta.json"), old.put("pendingCandidateDelete", id))
                    check(dir(id).renameTo(retired)) { "无法移出升级候选，原容器已保留" }
                    finishCandidateDelete(oldId, old, id)
                } else {
                    SafeFiles.deleteTree(dir(id)); SafeFiles.deleteTree(File(home, "runtime/$id"))
                }
                if (cleanup != null) {
                    try { volumeStore.deleteExclusiveSources(containerRoot, cleanup) }
                    catch (e: Exception) { throw IllegalStateException("容器已删除，但挂载数据未全部清理，请检查卷和映射来源", e) }
                }
            } finally {
                if (Files.notExists(dir(id).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    runCatching { lifecycleSettings.remove(id) }.onFailure { clientEvent("容器已删除，自动化设置清理失败", true) }
                }
                inventory.withLock { refresh() }
            }
        }
    }
    suspend fun removeContainer(id: String) = removeContainer(id, null)
    internal suspend fun removeContainer(id: String, cleanup: ContainerDeletion?) = withContext(Dispatchers.IO) {
        val oldId = lock(id).withLock {
            requireContainer(id)
            meta(id).optString("upgradeFromId").takeIf { it.isNotBlank() }?.also { valid(it) }
        }
        if (oldId == null) lock(id).withLock { removeContainerLocked(id, cleanup = cleanup) }
        else withContainerLocks(id, oldId) { removeContainerLocked(id, oldId, cleanup) }
    }
    suspend fun removeImage(id: String) = withContext(Dispatchers.IO) {
        lock("image-$id").withLock {
            requireCoreTargetIdle(imageDir(id))
            require(containers.value.none { it.imageId == id }) { "Image is referenced by a container" }
            SafeFiles.deleteTree(imageDir(id))
            Files.deleteIfExists(File(pendingImportRoot, "$id.json").toPath()); pendingImages.remove(id)
            inventory.withLock { refresh() }
        }
    }
    suspend fun update(id: String, cmd: List<String>?, env: Map<String, String>, workdir: String) = withContext(Dispatchers.IO) {
        lock(id).withLock {
            require(processes[id] == null) { "Stop container before editing" }
            val cfg = config(dir(id))
            RuntimeRules.environment(strings(cfg.optJSONArray("env")), env); RuntimeRules.workdir(cfg.optString("workingDir"), workdir)
            val m = meta(id).put("env", JSONObject(env)).put("workdir", workdir)
            if (cmd == null) m.remove("cmd") else m.put("cmd", JSONArray(cmd))
            save(File(dir(id), "meta.json"), m)
            inventory.withLock { refresh() }
        }
    }
    val mappingRootPath: String get() = volumeStore.workspace.root.canonicalPath
    fun listMappingSources(dir: String = "."): List<WorkspaceEntry> = volumeStore.workspace.entries(dir)
    suspend fun createMappingSource(path: String, kind: MountKind): String = withContext(Dispatchers.IO) {
        volumeMutex.withLock { volumeStore.workspace.createEmpty(path, kind); MountRules.workspacePath(path) }
    }
    private fun transferTemp(): File {
        val root = File(home.canonicalFile, "transfers")
        if (!Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(root.toPath())
        require(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) { "私有传输临时目录不安全" }
        return File(root, UUID.randomUUID().toString())
    }
    private suspend fun <T> transferActivity(action: suspend () -> T): T {
        synchronized(this) { activeTasks++ }
        try { service(strict = true); return action() }
        finally { synchronized(this) { activeTasks-- }; service() }
    }
    private suspend fun uriToTemp(uri: Uri, temp: File, maxBytes: Long) {
        val input = uriInput(uri) ?: error("无法读取所选文件")
        transferIo.streamToTemp(input, temp, maxBytes)
    }
    private suspend fun importMappingFrom(path: String, receive: suspend (File) -> Unit): String = withContext(Dispatchers.IO) {
        check(scope.isActive) { "引擎已经关闭" }
        transferActivity {
            val relative = MountRules.workspacePath(path)
            require(!Files.exists(volumeStore.workspace.path(relative).toPath(), LinkOption.NOFOLLOW_LINKS)) { "映射来源已存在，不覆盖" }
            val temp = transferTemp()
            try {
                receive(temp)
                volumeMutex.withLock { volumeStore.workspace.copyFrom(temp, relative, MountKind.FILE) }
                relative
            } finally { temp.delete() }
        }
    }
    suspend fun importMappingFile(uri: Uri, path: String): String = importMappingFrom(path) { uriToTemp(uri, it, 8L shl 30) }
    suspend fun importMappingFileStream(input: InputStream, path: String): String = transferIo.ownedTransfer(input) { claim ->
        importMappingFrom(path) { claim(); transferIo.streamToTemp(input, it, 8L shl 30) }
    }
    suspend fun importImage(uri: Uri, reference: String? = null): String = importImageFrom(reference) { uriToTemp(uri, it, 10L shl 30) }
    suspend fun importImageStream(input: InputStream, reference: String? = null): String = transferIo.ownedTransfer(input) { claim ->
        importImageFrom(reference) { claim(); transferIo.streamToTemp(input, it, 10L shl 30) }
    }
    private suspend fun importImageFrom(reference: String?, receive: suspend (File) -> Unit): String = withContext(Dispatchers.IO) {
        check(scope.isActive) { "引擎已经关闭" }
        require(reference == null || reference.isNotBlank()) { "镜像名称不能为空" }
        transferActivity {
            val imageId = id(); val temp = transferTemp(); pendingImages.add(imageId)
            atomicJson(File(pendingImportRoot, "$imageId.json"), JSONObject().put("id", imageId))
            try {
                receive(temp)
                lock("image-$imageId").withLock {
                    core(listOf("image-import", temp.canonicalPath, imageDir(imageId).canonicalPath) + listOfNotNull(reference?.trim()))
                    val cfg = config(imageDir(imageId))
                    require(cfg.getString("platform") == "linux/arm64" && cfg.optString("digest").isNotBlank() &&
                        Files.isDirectory(File(imageDir(imageId), "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS)) { "镜像导入没有提交完整 ARM64 对象" }
                    Files.deleteIfExists(File(pendingImportRoot, "$imageId.json").toPath())
                    recordImageFacts(imageId)
                    pendingImages.remove(imageId); inventory.withLock { refresh() }
                }
                imageId
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    // Never publish a failed import; no existing image is overwritten.
                    if (unreapedCores.none { coreTargets[it] == imageDir(imageId).canonicalPath }) {
                        runCatching { SafeFiles.deleteTree(imageDir(imageId)) }.onFailure { task("[import cleanup $imageId] ${it.message}") }
                        if (!Files.exists(imageDir(imageId).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                            Files.deleteIfExists(File(pendingImportRoot, "$imageId.json").toPath()); pendingImages.remove(imageId)
                        }
                    }
                    inventory.withLock { refresh() }
                }
                throw e
            } finally { temp.delete() }
        }
    }
    internal suspend fun backupContainer(id: String, uri: Uri,
        onProgress: (ContainerTransferProgress) -> Unit = {}, progress: (String) -> Unit = {},
    ) = backupContainerTo(id, 10L shl 30, onProgress, progress) { archive, report ->
        val output = uriOutput(uri) ?: error("无法写入所选位置")
        try {
            val input = try { archive.inputStream() } catch (e: Exception) {
                transferIo.closeOwnedTransfer(output)
                throw e
            }
            transferIo.copyStreams(input, output, 10L shl 30, report)
        } catch (e: Exception) {
            // Only the picker creates a new document specifically for this backup.
            runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri) }
            throw e
        }
    }

    internal suspend fun backupContainerStream(id: String, output: OutputStream,
        onProgress: (ContainerTransferProgress) -> Unit,
    ) = transferIo.ownedTransfer(output) { claim ->
        backupContainerTo(id, MCP_TRANSFER_MAX, onProgress, {}) { archive, report ->
            val input = archive.inputStream()
            claim()
            transferIo.copyStreams(input, output, MCP_TRANSFER_MAX, report)
        }
    }

    private suspend fun packContainer(id: String, archive: File, maxBytes: Long,
        onProgress: (ContainerTransferProgress) -> Unit, transaction: File? = null,
    ): Long {
        onProgress(ContainerTransferProgress("pack", 0))
        withFileNamespace(id, true) { ns, manifest ->
            if (isContainerActive(id)) throw BackupConflict("请先停止容器")
            config(dir(id))
            val paths = ns.mounts.map { it.source.canonicalFile }
            volumeStore.requireBackupIsolation(paths, (processes.keys + sessions.keys).filter(::isContainerActive), ::configuredMounts)
            val targets = listOfNotNull(dir(id).absolutePath, archive.path, transaction?.path) + paths.map { it.path }
            core(listOf("container-backup", manifest.path, archive.path), namespaceTargets = targets) { event ->
                event.archiveProgress("pack")?.let {
                    if (it.bytes > maxBytes) throw ArchiveSizeExceeded()
                    onProgress(it)
                }
            }
        }
        check(archive.canonicalFile == archive.absoluteFile && Files.isRegularFile(archive.toPath(), LinkOption.NOFOLLOW_LINKS))
        val length = archive.length()
        if (length > maxBytes) throw ArchiveSizeExceeded()
        check(length > 0L)
        currentCoroutineContext().ensureActive()
        return length
    }

    private suspend fun backupContainerTo(id: String, maxBytes: Long, onProgress: (ContainerTransferProgress) -> Unit,
        progress: (String) -> Unit, deliver: suspend (File, (Long) -> Unit) -> Unit,
    ) = withContext(Dispatchers.IO) {
        transferActivity {
            val archive = transferTemp()
            try {
                progress("pack")
                val length = packContainer(id, archive, maxBytes, onProgress)
                progress("write")
                onProgress(ContainerTransferProgress("write", 0, length))
                currentCoroutineContext().ensureActive()
                deliver(archive) { bytes -> onProgress(ContainerTransferProgress("write", bytes, length)) }
            } finally { cleanupFileTemps(archive) }
        }
    }

    internal suspend fun cloneContainer(id: String, name: String,
        onProgress: (ContainerTransferProgress) -> Unit = {}, progress: (String) -> Unit = {},
    ): String = restoreContainerFrom(name, onProgress, progress, {}, initialStage = "pack") { archive ->
        // Keep the sole archive inside the restore transaction so a restart can account for it.
        packContainer(id, archive, 10L shl 30, onProgress, transaction = archive.parentFile)
    }

    internal suspend fun restoreContainer(uri: Uri, name: String,
        onProgress: (ContainerTransferProgress) -> Unit = {}, progress: (String) -> Unit = {},
    ): String = restoreContainerFrom(name, onProgress, progress, {}) { archive ->
        val size = runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) it.getLong(0).takeIf { n -> n > 0 } else null
            }
        }.getOrNull()
        if (size != null && size > (10L shl 30)) throw ArchiveSizeExceeded()
        val input = uriInput(uri) ?: error("无法读取所选文件")
        transferIo.streamToTemp(input, archive, 10L shl 30) { onProgress(ContainerTransferProgress("read", it, size)) }
        if (size != null) check(archive.length() == size) { "备份文件大小已变化" }
    }

    internal suspend fun restoreContainerStream(input: InputStream, size: Long, name: String,
        onProgress: (ContainerTransferProgress) -> Unit, onPublished: (String) -> Unit,
    ): String = transferIo.ownedTransfer(input) { claim ->
        restoreContainerFrom(name, onProgress, {}, onPublished) { archive ->
            claim()
            transferIo.streamToTemp(input, archive, MCP_TRANSFER_MAX) { onProgress(ContainerTransferProgress("read", it, size)) }
            check(archive.length() == size)
        }
    }

    internal fun requireRestoreNameAvailable(label: String) {
        if (containers.value.any { it.name == label }) throw RestoreNameConflict()
    }

    private suspend fun restoreContainerFrom(name: String, onProgress: (ContainerTransferProgress) -> Unit,
        progress: (String) -> Unit, onPublished: (String) -> Unit, initialStage: String = "read",
        receive: suspend (File) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        val label = name.trim()
        require(label.isNotBlank() && label.none { it.isISOControl() }) { "容器名称无效" }
        requireRestoreNameAvailable(label)
        transferActivity {
            val newId = id()
            val tx = RestoreTransaction(home, newId)
            val work = tx.work
            var removeWork = false
            val archive = File(work, "backup")
            val unpacked = File(work, "payload")
            activeRestores.add(newId)
            try {
                tx.begin()
                removeWork = true
                progress(initialStage)
                receive(archive)
                progress("unpack")
                onProgress(ContainerTransferProgress("unpack", 0, archive.length()))
                core(listOf("container-restore", archive.path, unpacked.path), namespaceTargets = listOf(work.path)) { event ->
                    event.archiveProgress("unpack")?.let(onProgress)
                }
                requireCoreTargetIdle(work)
                val original = JSONObject(File(unpacked, "meta.json").readText())
                val mounts = volumeStore.readMounts(original, newId)
                val cfg = config(unpacked)
                val imageId = images.value.firstOrNull {
                    it.digest.isNotBlank() && it.digest == cfg.optString("digest") && it.reference == cfg.optString("image")
                }?.id ?: id()
                val settings = restoredSettings(original, cfg, label, imageId)
                volumeMutex.withLock { runtimeMountMutex.withLock { inventory.withLock {
                    requireRestoreNameAvailable(label)
                    requireStageAvailable(newId)
                    check(scope.isActive)
                    if (mounts.any { it.sourceKind == MountSource.WORKSPACE }) {
                        check(containers.value.filter { isContainerActive(it.id) }.none { active ->
                            configuredMounts(active.id).any { it.sourceKind == MountSource.WORKSPACE && it.sourcePath == "." }
                        }) { "请先停止映射整个工作区的容器" }
                    }
                    progress("publish")
                    onProgress(ContainerTransferProgress("publish", 0))
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) {
                        val created = mutableListOf<String>()
                        val stage = tx.stage
                        try {
                            val fresh = volumeStore.restorePayloads(File(unpacked, "mounts"), mounts, label, created, tx)
                            requireSourcesUnreserved(fresh)
                            settings.put("mounts", volumeStore.json(fresh))
                            for (entry in listOf("rootfs", "config.json")) {
                                Files.move(File(unpacked, entry).toPath(), File(stage, entry).toPath())
                            }
                            publishStage(newId, settings, stage)
                        } catch (e: Exception) {
                            if (Files.notExists(dir(newId).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                                runCatching { volumeStore.rollback(created) }.onFailure {
                                    removeWork = false
                                    e.addSuppressed(it)
                                }
                            } else removeWork = false
                            throw e
                        }
                        // Refresh before exposing DONE. A committed restore must survive a late timeout.
                        try { refresh() } finally { onPublished(newId) }
                    }
                } } }
                newId
            } finally {
                withContext(NonCancellable) {
                    if (removeWork && coreTargetIdle(work) && transferIo.idle) {
                        runCatching { SafeFiles.deleteTree(work) }.onFailure { task("恢复临时文件待核对") }
                    }
                    volumeMutex.withLock {
                        activeRestores.remove(newId)
                        recheckRestores()
                    }
                }
            }
        }
    }

    suspend fun exportImage(id: String, uri: Uri, format: String = "docker") = exportImageTo(id, format) { temp ->
        val output = uriOutput(uri) ?: error("无法写入所选归档位置")
        val input = try { Files.newInputStream(temp.toPath()) } catch (e: Exception) { runCatching { transferIo.closeOwnedTransfer(output) }.onFailure { e.addSuppressed(it) }; throw e }
        transferIo.copyStreams(input, output, 10L shl 30)
    }
    suspend fun exportImageStream(id: String, output: OutputStream, format: String = "docker") = transferIo.ownedTransfer(output) { claim ->
        exportImageTo(id, format) { temp ->
            val input = Files.newInputStream(temp.toPath()); claim(); transferIo.copyStreams(input, output, 10L shl 30)
        }
    }
    private suspend fun exportImageTo(id: String, format: String, deliver: suspend (File) -> Unit) = withContext(Dispatchers.IO) {
        check(scope.isActive) { "引擎已经关闭" }
        require(format in listOf("docker", "oci")) { "归档格式应为 docker 或 oci" }
        transferActivity {
            val temp = transferTemp()
            try {
                lock("image-$id").withLock {
                    config(imageDir(id)); core(listOf("image-export", imageDir(id).canonicalPath, temp.canonicalPath, format))
                    require(Files.isRegularFile(temp.toPath(), LinkOption.NOFOLLOW_LINKS)) { "镜像归档尚未完整生成" }
                }
                // A destination sees bytes only AFTER the core produced the complete archive.
                deliver(temp)
            } finally { temp.delete() }
        }
    }

    suspend fun setDefaultOpenPort(id: String, port: String?) = withContext(Dispatchers.IO) {
        val normalized = port?.let { raw ->
            val match = Regex("^([0-9]{1,5})(?:/tcp)?$", RegexOption.IGNORE_CASE).matchEntire(raw.trim())
            require(match != null) { "默认打开端口必须是单个 TCP 端口" }
            val number = match.groupValues[1].toInt(); require(number in 1..65535) { "端口须在 1–65535 范围内" }
            "$number/tcp"
        }
        lock(id).withLock {
            requireContainer(id)
            val m = meta(id)
            if (normalized == null) m.remove("defaultOpenPort") else m.put("defaultOpenPort", normalized)
            save(File(dir(id), "meta.json"), m); inventory.withLock { refresh() }
        }
    }
    fun imageDefaults(id: String): ImageDefaults = ImageDefaults.from(config(imageDir(id)))
    fun containerDefaults(id: String): ImageDefaults = defaultsFor(config(dir(id)), meta(id).getString("imageId"))
    suspend fun refreshImageMetadata(id: String, confirmedArchiveDigest: String? = null) = withContext(Dispatchers.IO) {
        lock("image-$id").withLock {
            val directory = imageDir(id)
            requireCoreTargetIdle(directory)
            val args = mutableListOf("metadata-refresh", directory.canonicalPath)
            if (confirmedArchiveDigest != null) {
                val saved = config(directory)
                require(images.value.any { it.id == id && it.canConfirmArchive && it.digest == confirmedArchiveDigest } &&
                    saved.optString("digest") == confirmedArchiveDigest &&
                    ImageLocalMetadata.read(directory).canConfirmArchive(saved, pullTaskStore.getOrNull(id) != null)) {
                    context.getString(R.string.home_archive_changed)
                }
                args.addAll(listOf("--confirm-archive", confirmedArchiveDigest))
            }
            core(args, namespaceTargets = listOf(directory.canonicalPath))
            inventory.withLock { refresh() }
        }
    }
    fun configuredMounts(id: String): List<VolumeMount> = volumeStore.readMounts(meta(id), id)
    internal suspend fun unavailableMappings(id: String): List<VolumeMount> = withContext(Dispatchers.IO) {
        volumeMutex.withLock { volumeStore.workspace.unavailableMappings(configuredMounts(id)) }
    }

    internal suspend fun repairMapping(id: String, old: VolumeMount, replacement: String?) = withContext(Dispatchers.IO) {
        lock(id).withLock { volumeMutex.withLock { runtimeMountMutex.withLock {
            requireContainer(id)
            check(scope.isActive && processes[id] == null && sessions[id].isNullOrEmpty()) { "请先停止容器和终端会话" }
            requireCoreTargetIdle(dir(id))
            val current = meta(id)
            check(!current.optBoolean("upgradeRestoreRequired") && current.optBoolean("upgradeDataReady", true)) {
                "请先核对升级恢复状态"
            }
            val mounts = volumeStore.readMounts(current, id)
            val next = volumeStore.workspace.repairMapping(mounts, old, replacement)
            requireSourcesUnreserved(mounts + next)
            val updated = JSONObject(current.toString()).put("schemaVersion", 3).put("mounts", volumeStore.json(next))
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                save(File(dir(id), "meta.prev.json"), current)
                save(File(dir(id), "meta.json"), updated)
                inventory.withLock { refresh() }
            }
        } } }
    }

    suspend fun removeVolume(id: String) = withContext(Dispatchers.IO) {
        volumeMutex.withLock { requireCoreTargetIdle(volumeStore.directory(id)); volumeStore.remove(id, containerRoot); inventory.withLock { refresh() } }
    }
    suspend fun editAndRestart(id: String, cmd: List<String>?, env: Map<String, String>, workdir: String,
        ports: List<String>?, mounts: List<MountRequest>, restart: Boolean, name: String? = null,
        expectedMounts: List<VolumeMount>? = null) = withContext(Dispatchers.IO) {
        require(name == null || name.isNotBlank()) { "容器名称不能为空" }
        MountRules.validate(mounts)
        val normalizedPorts = ports?.let { ConfigEdits.ports(it.joinToString(" ")) }
        lock(id).withLock {
            val wasRunning = processes[id]?.isAlive == true
            require(!wasRunning || restart) { "运行中保存需要确认停止并重启" }
            // UI confirmation may have been sampled before another stop/natural exit.
            // Saving an edit must never revive a generation that is already stopped.
            val effectiveRestart = restart && wasRunning
            val cfg = config(dir(id))
            RuntimeRules.environment(strings(cfg.optJSONArray("env")), env)
            RuntimeRules.workdir(cfg.optString("workingDir"), workdir)
            val old = meta(id); val previousMounts = volumeStore.readMounts(old, id)
            check(expectedMounts == null || expectedMounts == previousMounts) { "保存的挂载已变化，请重新载入配置后再试" }
            // Reject a known broken retained mapping before stopping a healthy generation.
            volumeMutex.withLock {
                val retained = mounts.filter { it.sourceKind == MountSource.WORKSPACE }
                    .associateBy { MountRules.workspacePath(it.sourcePath) }
                previousMounts.filter { it.sourceKind == MountSource.WORKSPACE && it.sourcePath in retained }
                    .forEach { volumeStore.source(it) }
            }
            save(File(dir(id), "meta.prev.json"), old)
            if (processes[id] != null) stopLocked(id)
            var committed = false
            try {
                volumeMutex.withLock {
                    val nextMounts = volumeStore.prepare(mounts, dir(id), old.getString("name"), previousMounts)
                    try {
                        val next = JSONObject(old.toString()).put("schemaVersion", 3).put("name", name ?: old.getString("name")).put("env", JSONObject(env)).put("workdir", workdir)
                            .put("mounts", volumeStore.json(nextMounts.mounts))
                        if (cmd == null) next.remove("cmd") else next.put("cmd", JSONArray(cmd))
                        if (normalizedPorts == null) next.remove("portsOverride") else next.put("portsOverride", JSONArray(normalizedPorts))
                        save(File(dir(id), "meta.json"), next)
                        committed = true
                    } catch (failure: Exception) {
                        // Only undisclosed sources can be removed, while still holding the original lock.
                        runCatching { volumeStore.rollback(nextMounts.created) }.onFailure(failure::addSuppressed)
                        throw failure
                    }
                    inventory.withLock { refresh() }
                }
                // Launch/cleanup must never retain the global volume lock. The
                // container lock keeps this generation/configuration serialized.
                if (effectiveRestart) {
                    startLocked(id)
                    check(processes[id]?.isAlive == true) { "新配置进程已退出" }
                }
                journal.append(LogSource.CLIENT, "已保存容器配置" + if (effectiveRestart) "并重启" else "", scope = id)
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    // A timeout is not permission to overwrite mounts or restart.
                    // Keep the current config and generation if it cannot stop.
                    try { if (processes[id] != null || !sessions[id].isNullOrEmpty()) stopLocked(id) }
                    catch (cleanup: Exception) {
                        e.addSuppressed(cleanup)
                        throw IllegalStateException("保存或启动失败，进程仍在清理；保留当前配置，未启动另一代", e)
                    }
                    volumeMutex.withLock {
                        // Published sources may already be shared or have received writes.
                        if (committed) recoverySave(File(dir(id), "meta.json"), old)
                        inventory.withLock { refresh() }
                    }
                    if (wasRunning) runCatching { startLocked(id) }.onFailure { task("[config restore] ${it.javaClass.simpleName}") }
                }
                throw IllegalStateException("保存或启动失败，已恢复旧配置（数据内容不自动回退）", e)
            }
        }
    }
    private fun requireSourcesUnreserved(mounts: List<VolumeMount>) {
        require(mounts.all { mount ->
            val key = sourceKey(mount)
            reservedSources.keys.none { reserved -> reserved == key || (key.startsWith("workspace:") && reserved.startsWith("workspace:") &&
                (mount.sourcePath == "." || reserved.removePrefix("workspace:") == "." || key.startsWith("$reserved/") || reserved.startsWith("$key/"))) }
        }) { "来源正在升级复制，请等待完成" }
    }
    private fun fileNamespace(id: String): ContainerNamespace {
        requireContainer(id)
        val root = File(dir(id), "rootfs")
        require(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) { "rootfs不是非链接目录" }
        return ContainerNamespace(root.canonicalFile, volumeStore.readMounts(meta(id), id).map {
            FileMount(volumeStore.source(it).canonicalFile, it.target, it.kind)
        })
    }
    private fun terminalDimensions(rows: Int, cols: Int) { require(rows in 1..1000 && cols in 1..1000) { "终端尺寸须在1–1000行列" } }
    suspend fun openTerminal(containerId: String, shell: String = "/bin/sh", rows: Int = 24, cols: Int = 80, terminalType: String? = null): String = withContext(Dispatchers.IO) {
        require(terminalType == null || terminalType == "dumb") { "不支持的终端类型" }
        terminalDimensions(rows, cols); val sessionId = id()
        val run = lock(containerId).withLock { volumeMutex.withLock { runtimeMountMutex.withLock {
            check(scope.isActive) { "引擎已经关闭" }
            require(processes[containerId]?.isAlive == true && containers.value.any { it.id == containerId && it.state == Status.RUNNING }) { "交互终端需要正在运行的容器" }
            requireSourcesUnreserved(volumeStore.readMounts(meta(containerId), containerId))
            val namespace = fileNamespace(containerId); val validatedShell = namespace.requireShell(shell)
            val (args, imageEnv) = argv(containerId, listOf(validatedShell))
            val env = imageEnv.toMutableMap().apply {
                if (terminalType != null) put("TERM", terminalType) else putIfAbsent("TERM", "xterm-256color")
            }
            service(strict = true); terminalStore.create(sessionId, containerId)
            val process = try { launchRuntime(containerId, listOf(File(native, "libcore.so").canonicalPath, "pty-run", rows.toString(), cols.toString(), "--") + args, env) }
            catch (e: Exception) { terminalStore.update(sessionId, "ERROR", error = e.message, closed = true); throw e }
            val terminal = TerminalRun(sessionId, containerId, process)
            terminal.reader = scope.async(start = CoroutineStart.LAZY) {
                try {
                    runInterruptible {
                        process.inputStream.use { input ->
                            val line = java.io.ByteArrayOutputStream(); val bytes = ByteArray(8192)
                            while (true) {
                                val n = input.read(bytes); if (n < 0) break
                                for (i in 0 until n) {
                                    val b = bytes[i]
                                    if (b == '\n'.code.toByte()) {
                                        if (line.size() > 0) terminalEvent(terminal, JSONObject(line.toString("UTF-8")))
                                        line.reset()
                                    } else { require(line.size() < 131072) { "终端协议行过大" }; line.write(b.toInt()) }
                                }
                            }
                            require(line.size() == 0) { "终端协议被截断" }
                        }
                    }
                } catch (e: Exception) {
                    terminal.error = e.message ?: "终端读取失败"; terminal.ready.completeExceptionally(e)
                    failTerminalInputs(terminal, IllegalStateException("终端输入结果未知：${terminal.error}", e))
                    terminalStore.update(sessionId, "ERROR", error = terminal.error)
                    throw e
                } finally {
                    failTerminalInputs(terminal, IllegalStateException("终端输入结果未知：PTY输出通道已结束"))
                }
            }
            // Capture native process, reader and session while launch locks are held.
            terminalRuns[sessionId] = terminal
            sessions.computeIfAbsent(containerId) { ConcurrentHashMap.newKeySet() }.add(process)
            execReaders[process] = terminal.reader
            terminal.reader.invokeOnCompletion { cause ->
                if (cause != null) scope.launch { lock(containerId).withLock { runCatching { finishTerminal(terminal, requested = false) } } }
            }
            terminal.reader.start()
            scope.launch {
                try {
                    awaitProcessExit(process)
                    lock(containerId).withLock { if (terminalRuns[sessionId] === terminal) finishTerminal(terminal, requested = false) }
                } catch (e: Exception) {
                    if (terminalRuns[sessionId] === terminal) terminalStore.update(sessionId, "ERROR", error = e.message)
                }
            }
            service(); terminal
        } } }
        try { withTimeout(5000) { run.ready.await() }; sessionId }
        catch (e: Exception) {
            withContext(NonCancellable) { runCatching { lock(containerId).withLock { finishTerminal(run, requested = true) } }.onFailure { e.addSuppressed(it) } }
            throw e
        }
    }
    private fun failTerminalInputs(run: TerminalRun, error: Exception) = synchronized(run.inputLock) {
        run.pendingInputs.values.forEach { it.accepted.completeExceptionally(error) }
        run.pendingInputs.clear()
    }
    private fun terminalEvent(run: TerminalRun, event: JSONObject) {
        require(event.optString("stage") == "terminal") { "无效终端协议事件" }
        when (event.getString("type")) {
            "ready" -> { require(!run.ready.isCompleted && !run.stopping) { "重复或过期terminal ready" }; terminalStore.update(run.id, "RUNNING"); run.ready.complete(Unit) }
            "output" -> {
                require(run.ready.isCompleted && !run.ready.isCancelled && run.reportedExit == null) { "终端输出顺序错误" }
                val data = java.util.Base64.getDecoder().decode(event.getString("dataBase64")); require(data.size <= 65536)
                terminalStore.append(run.id, data)
            }
            "input-accepted", "input-refused" -> synchronized(run.inputLock) {
                // Once failure/close has abandoned pending input, a late ACK cannot revive it or corrupt cleanup.
                if (run.stopping || run.error != null) return@synchronized
                val request = event.opt("requestId")
                val bytes = event.opt("bytes")
                require((request is Int || request is Long) && (request as Number).toLong() > 0 &&
                    (bytes is Int || bytes is Long) && (bytes as Number).toLong() in 0..65536) { "PTY输入确认协议错误：无效requestId或bytes" }
                val requestId = (request as Number).toLong()
                val pending = run.pendingInputs[requestId] ?: error("PTY输入确认协议错误：未知或重复requestId")
                if (event.getString("type") == "input-refused") {
                    require(pending.protectedLine && (bytes as Number).toLong() == 0L)
                    run.pendingInputs.remove(requestId)
                    pending.accepted.completeExceptionally(ProtectedTerminalInputRefused())
                    return@synchronized
                }
                require((bytes as Number).toLong() == pending.bytes.toLong()) { "PTY输入确认协议错误：字节数不匹配" }
                terminalStore.inputAccepted(run.id, pending.bytes)
                run.pendingInputs.remove(requestId)
                pending.accepted.complete(Unit)
                Unit
            }
            "exit" -> {
                require(run.reportedExit == null); run.reportedExit = event.getInt("exitCode")
                failTerminalInputs(run, IllegalStateException("终端输入结果未知：PTY已退出"))
            }
            "error" -> {
                run.error = event.optString("message", "PTY启动失败")
                val failure = IllegalStateException("PTY拒收或输入结果未知：${run.error}")
                run.ready.completeExceptionally(failure); failTerminalInputs(run, failure)
                terminalStore.update(run.id, "ERROR", error = run.error)
            }
            else -> error("未知终端事件")
        }
    }
    private suspend fun terminalFrameLocked(run: TerminalRun, event: JSONObject) {
        require((event.optString("type") == "close" || (!run.stopping && run.error == null)) && terminalRuns[run.id] === run && run.process.isAlive) { "终端已经关闭、失败或正在收尾" }
        val bytes = (event.toString() + "\n").toByteArray(Charsets.UTF_8)
        val writing = scope.async(start = CoroutineStart.LAZY) { runInterruptible { run.process.outputStream.write(bytes); run.process.outputStream.flush() } }
        run.writes.add(writing); writing.invokeOnCompletion { run.writes.remove(writing) }; writing.start()
        try { withTimeout(3000) { writing.await() } }
        finally { if (!writing.isCompleted) writing.cancel() }
    }
    private suspend fun terminalFrame(run: TerminalRun, event: JSONObject) = run.writerMutex.withLock { terminalFrameLocked(run, event) }
    private suspend fun terminalAction(sessionId: String, event: JSONObject) = withContext(Dispatchers.IO) {
        val run = terminalRuns[sessionId] ?: error("终端不在运行")
        // A viewport can disappear during a resize. Complete an in-flight frame so a UI
        // cancellation never interrupts JSONL halfway through or shuts down the PTY.
        try { withContext(NonCancellable) { terminalFrame(run, event) } }
        catch (e: Exception) {
            run.error = e.message ?: "终端输入失败"
            withContext(NonCancellable) { runCatching { lock(run.containerId).withLock { finishTerminal(run, requested = true) } }.onFailure { e.addSuppressed(it) } }
            throw e
        }
    }
    suspend fun sendTerminalInput(sessionId: String, input: String) =
        sendTerminalFrameInput(sessionId, input, protectedLine = false)

    internal suspend fun sendProtectedTerminalLine(sessionId: String, line: String) {
        require(validProtectedTerminalLine(line))
        sendTerminalFrameInput(sessionId, line + "\r", protectedLine = true)
    }

    private suspend fun sendTerminalFrameInput(sessionId: String, input: String, protectedLine: Boolean) = withContext(Dispatchers.IO) {
        val bytes = input.toByteArray(Charsets.UTF_8); require(bytes.size <= 65536) { "单次终端输入不能超过65536字节" }
        require(terminalInputAckTimeoutMs > 0)
        val run = terminalRuns[sessionId] ?: error("终端不在运行")
        try {
            run.writerMutex.withLock {
                val pending = TerminalInput(bytes.size, protectedLine)
                val requestId = synchronized(run.inputLock) {
                    check(!run.stopping && run.error == null && run.process.isAlive && terminalRuns[sessionId] === run) { "终端已经关闭、失败或正在收尾" }
                    check(run.nextInputRequestId > 0 && run.nextInputRequestId < Long.MAX_VALUE) { "PTY输入requestId已耗尽" }
                    val next = run.nextInputRequestId++
                    // Register and count before writing: the reader can receive an immediate ACK after flush.
                    terminalStore.inputSubmitted(sessionId, bytes.size)
                    run.pendingInputs[next] = pending
                    next
                }
                try {
                    terminalFrameLocked(run, JSONObject().put("type", if (protectedLine) "protected-input" else "input").put("requestId", requestId)
                        .put("dataBase64", java.util.Base64.getEncoder().encodeToString(bytes)))
                    try { withTimeout(terminalInputAckTimeoutMs) { pending.accepted.await() } }
                    catch (e: TimeoutCancellationException) {
                        throw IllegalStateException("PTY输入确认超时，结果未知；不得自动重发", e)
                    }
                } catch (e: ProtectedTerminalInputRefused) {
                    throw e
                } catch (e: Exception) {
                    val failure = if (e is TimeoutCancellationException)
                        IllegalStateException("PTY输入提交超时，结果未知；不得自动重发", e) else e
                    run.error = failure.message ?: "终端输入失败，结果未知；不得自动重发"
                    failTerminalInputs(run, IllegalStateException("终端输入结果未知：${run.error}", failure))
                    throw failure
                } finally {
                    synchronized(run.inputLock) { run.pendingInputs.remove(requestId) }
                }
            }
        } catch (e: ProtectedTerminalInputRefused) {
            // The master wrote no bytes. Leave the session running, without a retry.
            throw e
        } catch (e: Exception) {
            run.error = e.message ?: "终端输入失败，结果未知；不得自动重发"
            failTerminalInputs(run, IllegalStateException("终端输入结果未知：${run.error}", e))
            withContext(NonCancellable) {
                runCatching { lock(run.containerId).withLock { finishTerminal(run, requested = true) } }.onFailure { e.addSuppressed(it) }
            }
            throw e
        }
    }
    suspend fun resizeTerminal(sessionId: String, rows: Int, cols: Int) {
        terminalDimensions(rows, cols); terminalAction(sessionId, JSONObject().put("type", "resize").put("rows", rows).put("cols", cols))
    }
    suspend fun readTerminalOutput(sessionId: String, afterSequence: Long = 0, maxBytes: Int = 65536): TerminalOutput =
        terminalStore.read(sessionId, afterSequence, maxBytes)
    suspend fun closeTerminal(sessionId: String) = withContext(Dispatchers.IO) {
        val run = terminalRuns[sessionId]
        if (run == null) { require(terminalStore.row(sessionId).state in listOf("CLOSED", "ERROR")); return@withContext }
        lock(run.containerId).withLock { finishTerminal(run, requested = true) }
    }
    /** Called with container lock. Failed cleanup stays registered and cannot hide a writer. */
    private suspend fun finishTerminal(run: TerminalRun, requested: Boolean, deadline: Long = System.nanoTime() + 4_000_000_000L) = withContext(NonCancellable) {
        if (terminalRuns[run.id] !== run) return@withContext
        val sendClose = requested && !run.stopping && run.process.isAlive
        try {
            withTimeout(remaining(deadline)) {
                // A dead wrapper can still have ready, ACK, output and exit frames in its pipe.
                // isAlive already rejects new writes. Keep pending ACKs valid until EOF.
                if (!requested && !run.process.isAlive && !run.reader.isCompleted) {
                    terminalStore.update(run.id, "CLOSING", error = run.error)
                    if (withTimeoutOrNull(1000) { run.reader.join(); true } != true && run.error == null) {
                        run.error = "PTY退出后读取超时，末尾输出可能不完整"
                    }
                }
                synchronized(run.inputLock) {
                    run.stopping = true
                    failTerminalInputs(run, IllegalStateException("终端输入结果未知：会话正在关闭；不得自动重发"))
                }
                if (sendClose) {
                    withTimeoutOrNull(200) { runCatching { terminalFrame(run, JSONObject().put("type", "close")) } }
                }
                terminalStore.update(run.id, "CLOSING", error = run.error)
                terminate(run.process, deadline)
                // Android interrupts a pending read if another thread closes its pipe.
                // Allow the PTY's final output and exit frame to reach EOF first. Natural
                // exit already had a grace period above while ACKs were still accepted.
                drainReader(run.process, run.reader, eofWaitMs = if (requested) 1000 else 150)
                closeProcessIo(run.process)
                val writes = run.writes.toList(); writes.forEach { it.cancel() }
                check(withTimeoutOrNull(600) { writes.joinAll(); true } == true) { "终端输入IO仍在收尾" }
                val code = run.reportedExit ?: run.process.exitValue()
                if (!requested && run.reportedExit == null && run.error == null) run.error = "PTY缺少退出事件（wrapper exit $code）"
                terminalRuns.remove(run.id, run); sessions[run.containerId]?.remove(run.process); execReaders.remove(run.process)
                releaseRuntime(run.process)
                terminalStore.update(run.id, if (run.error == null) "CLOSED" else "ERROR", code, run.error, closed = true)
                run.ready.completeExceptionally(IllegalStateException(run.error ?: "终端已结束"))
            }
        } catch (e: Exception) {
            run.error = e.message; terminalStore.update(run.id, "ERROR", error = e.message)
            throw e
        } finally { service() }
    }

    private fun cleanupFileTemps(vararg files: File) {
        files.forEach { file ->
            val path = file.canonicalPath
            if (unreapedCores.none { coreTargets[it] == path || coreNamespaceTargets[it].orEmpty().contains(path) }) Files.deleteIfExists(file.toPath())
        }
    }
    private fun writePrivateTemp(file: File, data: ByteArray) {
        Files.newOutputStream(file.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).use { it.write(data) }
    }
    private suspend fun <T> withFileNamespace(id: String, mutation: Boolean, action: suspend (ContainerNamespace, File) -> T): T = withContext(Dispatchers.IO) {
        lock(id).withLock { volumeMutex.withLock { runtimeMountMutex.withLock {
            check(scope.isActive) { "引擎已经关闭" }
            val namespace = fileNamespace(id)
            val mounts = volumeStore.readMounts(meta(id), id)
            requireSourcesUnreserved(mounts)
            requireCoreTargetIdle(dir(id)); namespace.mounts.forEach { requireCoreTargetIdle(it.source) }
            if (mutation) {
                val saved = meta(id)
                require(!saved.optBoolean("upgradeRestoreRequired") && (!saved.has("upgradeDataReady") || saved.optBoolean("upgradeDataReady"))) { "数据恢复未确认，不能修改候选文件" }
            }
            val manifest = transferTemp()
            try { writePrivateTemp(manifest, namespace.json().toString().toByteArray()); action(namespace, manifest) }
            finally { cleanupFileTemps(manifest) }
        } } }
    }
    private suspend fun fsOperation(namespace: ContainerNamespace, manifest: File, operation: String, args: List<String>, temps: List<File> = emptyList()): JSONObject {
        var event: JSONObject? = null
        val targets = listOf(namespace.rootfs.canonicalPath, manifest.canonicalPath) + namespace.mounts.map { it.source.canonicalPath } + temps.map { it.canonicalPath }
        core(listOf("fs-$operation", manifest.canonicalPath) + args, namespaceTargets = targets) { value ->
            if (value.optString("stage") == "fs" && value.optString("type") == "error") {
                val failure = browserFileFailure(value.optString("message"))
                if (operation == "batch") throw BatchFileFailure(value.optInt("completed", 0), failure.hint)
                throw failure
            }
            if (value.optString("stage") == "fs" && value.optString("type") == operation) {
                require(event == null) { "重复文件操作结果" }; event = value
            }
        }
        return event ?: error("文件操作缺少完整结果")
    }
    suspend fun listContainerFiles(id: String, path: String = "/", offset: Int = 0, limit: Int = FILE_LIST_DEFAULT_LIMIT): ContainerFileListing {
        require(offset >= 0) { "offset 必须大于等于 0" }
        require(limit in 1..FILE_LIST_MAX_LIMIT) { "limit 必须在 1..$FILE_LIST_MAX_LIMIT 范围内" }
        val guest = ContainerNamespace.guestPath(path)
        return withFileNamespace(id, false) { namespace, manifest ->
            val value = fsOperation(namespace, manifest, "list", listOf(guest, offset.toString(), limit.toString()))
            require(value.getString("path") == guest)
            val entries = value.getJSONArray("entries"); require(entries.length() <= limit)
            val seenPaths = HashSet<String>()
            val result = (0 until entries.length()).map { index ->
                val e = entries.getJSONObject(index); val entryPath = ContainerNamespace.guestPath(e.getString("path"))
                require(seenPaths.add(entryPath)) { "文件列表包含重复路径" }
                require(entryPath.substringBeforeLast('/', "").ifEmpty { "/" } == guest && e.getString("name") == entryPath.substringAfterLast('/')) { "文件列表返回路径不属于请求目录" }
                val kind = e.getString("kind"); require(kind in listOf("file", "directory", "symlink"))
                val size = e.getLong("size"); require(size >= 0)
                val mode = e.getString("mode"); require(mode.matches(Regex("0?[0-7]{3,4}")))
                ContainerFileEntry(e.getString("name"), entryPath, kind, size, mode, e.getLong("modifiedMs"),
                    e.getBoolean("mounted"), e.optString("identity", ""))
            }
            val total = value.getInt("total"); require(total >= 0)
            val next = if (value.isNull("nextOffset")) null else value.getInt("nextOffset").also { require(it > offset && it <= total) }
            val skipped = value.optInt("skippedNonUtf8", 0)
            require(skipped >= 0)
            ContainerFileListing(guest, result, total, next, skipped)
        }
    }
    private suspend fun readFileTemp(namespace: ContainerNamespace, manifest: File, guest: String, output: File, maxBytes: Long): JSONObject {
        val value = fsOperation(namespace, manifest, "read", listOf(guest, output.canonicalPath, maxBytes.toString()), listOf(output))
        require(Files.isRegularFile(output.toPath(), LinkOption.NOFOLLOW_LINKS) && output.length() <= maxBytes) { "读取输出不是完整私有文件" }
        require(value.getLong("size") >= output.length() && value.getString("sha256").matches(Regex("[a-fA-F0-9]{64}")))
        require(value.getBoolean("truncated") == (value.getLong("size") > output.length())) { "文件读取长度不一致" }
        return value
    }
    suspend fun readContainerFile(id: String, path: String, maxBytes: Int = 262144): FileReadResult {
        val guest = ContainerNamespace.guestPath(path); require(maxBytes in 0..16777216) { "文件读取上限为16MiB" }
        return withFileNamespace(id, false) { namespace, manifest ->
            val output = transferTemp()
            try {
                val value = readFileTemp(namespace, manifest, guest, output, maxBytes.toLong()); val bytes = output.readBytes()
                val text = runCatching { Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrNull()
                FileReadResult(java.util.Base64.getEncoder().encodeToString(bytes), text, value.getLong("size"), value.getString("sha256").lowercase(), value.getBoolean("truncated"))
            } finally { cleanupFileTemps(output) }
        }
    }
    suspend fun writeContainerFile(id: String, path: String, data: ByteArray, overwrite: Boolean = false, expectedSha256: String? = null) {
        require(data.size <= 64 * 1048576) { "单次写入上限为64MiB" }
        require(expectedSha256 == null || expectedSha256.matches(Regex("[a-fA-F0-9]{64}"))) { "无效SHA256" }
        withFileNamespace(id, true) { namespace, manifest ->
            val guest = namespace.requireMutation(path, protectMountRoots = false); val input = transferTemp()
            try {
                writePrivateTemp(input, data)
                fsOperation(namespace, manifest, "write", listOf(guest, input.canonicalPath, overwrite.toString(), expectedSha256?.lowercase() ?: "-"), listOf(input))
            } finally { cleanupFileTemps(input) }
        }
    }
    suspend fun importContainerFile(id: String, path: String, uri: Uri, overwrite: Boolean = false) = withContext(Dispatchers.IO) {
        // Read the provider without holding any container locks. Refuse to publish
        // if a concurrent edit or upgrade changed the destination namespace.
        val initial = withFileNamespace(id, true) { namespace, _ ->
            namespace.requireMutation(path, protectMountRoots = false)
            namespace
        }
        transferActivity {
            val input = transferTemp()
            try {
                uriToTemp(uri, input, 64L * 1048576)
                withFileNamespace(id, true) { namespace, manifest ->
                    check(initial.rootfs == namespace.rootfs && initial.mounts == namespace.mounts) { "导入期间挂载已变化，请重新选择文件" }
                    val guest = namespace.requireMutation(path, protectMountRoots = false)
                    fsOperation(namespace, manifest, "write", listOf(guest, input.canonicalPath, overwrite.toString(), "-"), listOf(input))
                    Unit
                }
            } finally { cleanupFileTemps(input) }
        }
    }
    suspend fun exportContainerFile(id: String, path: String, uri: Uri) = withContext(Dispatchers.IO) {
        val guest = ContainerNamespace.guestPath(path)
        transferActivity {
            val output = transferTemp()
            try {
                withFileNamespace(id, false) { namespace, manifest ->
                    val value = readFileTemp(namespace, manifest, guest, output, 10L shl 30)
                    require(!value.getBoolean("truncated")) { "文件超过导出上限，未打开目的文档" }
                }
                val input = Files.newInputStream(output.toPath())
                val destination = try { uriOutput(uri) ?: error("无法写入所选文档") } catch (e: Exception) { input.close(); throw e }
                transferIo.copyStreams(input, destination, 10L shl 30)
            } finally { cleanupFileTemps(output) }
        }
    }
    suspend fun createContainerDirectory(id: String, path: String) {
        withFileNamespace(id, true) { namespace, manifest -> fsOperation(namespace, manifest, "mkdir", listOf(namespace.requireMutation(path))) }
    }
    suspend fun renameContainerPath(id: String, from: String, to: String) {
        withFileNamespace(id, true) { namespace, manifest -> fsOperation(namespace, manifest, "rename", listOf(namespace.requireMutation(from), namespace.requireMutation(to))) }
    }
    internal suspend fun batchContainerFiles(
        id: String,
        entries: List<ContainerFileEntry>,
        action: BatchAction,
        target: String = "",
        confirmedDelete: Boolean = false,
    ) {
        withFileNamespace(id, true) { namespace, manifest ->
            val request = selectionRequest(namespace, entries, action, target, confirmedDelete)
            val input = transferTemp()
            try {
                writePrivateTemp(input, request.toString().toByteArray())
                val result = fsOperation(namespace, manifest, "batch", listOf(input.canonicalPath), listOf(input))
                check(result.getInt("completed") == entries.size) { "批量操作未确认完成" }
            } finally { cleanupFileTemps(input) }
        }
    }
    suspend fun deleteContainerPath(id: String, path: String, recursive: Boolean = false) {
        withFileNamespace(id, true) { namespace, manifest -> fsOperation(namespace, manifest, "delete", listOf(namespace.requireMutation(path), recursive.toString())) }
    }

    internal fun previousLaunchSettings(id: String): JSONObject {
        val current = meta(id)
        val file = File(dir(id), "meta.prev.json")
        check(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
        val previous = JSONObject(file.readText())
        check(previous.getString("imageId") == current.getString("imageId"))
        previous.getJSONObject("env")
        previous.getString("name")
        return previous
    }

    fun editable(id: String): JSONObject = meta(id)
    fun logs(id: String): String { val f = File(dir(id), "container.log"); return synchronized(f.path.intern()) { if (f.exists()) f.readText().takeLast(32768) else "暂无日志" } }
    suspend fun exec(id: String, command: List<String>): String = withContext(Dispatchers.IO) {
        require(command.isNotEmpty())
        val (p, reading) = lock(id).withLock { runtimeMountMutex.withLock {
            require(processes[id]?.isAlive == true) { "Exec requires a running container" }
            val mounts = volumeStore.readMounts(meta(id), id)
            requireSourcesUnreserved(mounts)
            val (a, e) = argv(id, command)
            val process = launchRuntime(id, a, e)
            val reader = scope.async(start = CoroutineStart.LAZY) {
                runInterruptible {
                    process.outputStream.close()
                    val out = StringBuilder(); val b = CharArray(4096)
                    process.inputStream.reader(Charsets.UTF_8).use { s -> while (true) {
                        val n = s.read(b); if (n < 0) break
                        out.append(b, 0, n)
                        if (out.length > 65536) {
                            val cut = out.length - 65536
                            out.delete(0, cut + if (out[cut].isLowSurrogate()) 1 else 0)
                        }
                    } }
                    out.toString()
                }
            }
            // Register both before a container stop can acquire this same lock.
            sessions.computeIfAbsent(id) { ConcurrentHashMap.newKeySet() }.add(process)
            execReaders[process] = reader; reader.start(); service()
            process to reader
        } }
        try { reading.await() + "\n[exec exit ${awaitProcessExit(p)}]" }
        finally {
            withContext(NonCancellable) {
                try {
                    terminate(p); closeProcessIo(p); drainReader(p, execReaders[p])
                    sessions[id]?.remove(p); execReaders.remove(p); releaseRuntime(p)
                } finally { service() }
            }
        }
    }
    internal fun stopAll() { scope.launch {
        (containers.value.map { it.id } + processes.keys + sessions.keys).toSet().forEach { id ->
            runCatching { lock(id).withLock { if (processes.containsKey(id) || !sessions[id].isNullOrEmpty()) stopLocked(id) } }
                .onFailure { e -> task("[stop $id] ${e.javaClass.simpleName}") }
        }
    } }
    internal suspend fun awaitExitCleanup() { exitJobs.entries.filter { !it.key.isAlive }.forEach { it.value.join() } }
    internal suspend fun shutdown() = withContext(NonCancellable) {
        automationClosing = true
        cancelAllAutomaticRestarts()
        if (terminalUiStateDelegate.isInitialized()) terminalUiStateDelegate.value.close()
        val creating = synchronized(createRegistryLock) {
            createAccepting = false
            createJobs.values.toList()
        }
        creating.forEach { it.cancel() }
        check(withTimeoutOrNull(7000) { creating.joinAll(); true } == true) { "容器创建仍在收尾，不能宣称引擎已关闭" }
        val upgrading = upgradeRuns.values.toList().map { it.job }
        upgrading.forEach { it.cancel() }
        check(withTimeoutOrNull(7000) { upgrading.joinAll(); true } == true) { "升级备份仍在收尾，不能宣称引擎已关闭" }
        documentTransfers.shutdown()
        transferIo.shutdown()
        pullRuns.keys.toList().forEach { stopPull(it, remove = false, paused = false) }
        unreapedCores.toList().forEach { p ->
            terminate(p); drainCore(p); closeProcessIo(p); check(settledCore(p)); unreapedCores.remove(p)
            coreReaders.remove(p); coreTargets.remove(p); coreNamespaceTargets.remove(p); ioClosers.remove(p); terminationLocks.remove(p)
        }
        (processes.keys + sessions.keys).toSet().forEach { stop(it) }
        awaitExitCleanup(); scope.cancel()
    }
}
