package dev.prootdesk

import android.content.Context
import android.net.Uri
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Entry point shared by the UI, services and MCP. Collaborators belong to this engine only. */
class Engine internal constructor(
    context: Context,
    launch: ((ProcessBuilder) -> Process)? = null,
    syncService: (Context) -> Unit = { ContainerService.sync(it) },
) {
    companion object {
        @Volatile private var instance: Engine? = null
        fun get(c: Context): Engine = instance ?: synchronized(this) {
            instance ?: Engine(c.applicationContext).also { instance = it }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val home = context.filesDir
    internal val lifecycleSettings = ContainerLifecycleSettings(context)
    internal val crashRecovery = CrashRecovery(home)
    private val downloadSettings = DownloadSettings(home)
    private val pullTaskStore = PullTaskStore(home)
    private val createTaskStore = CreateTaskStore(home)
    private val activity = EngineActivity(context, syncService)
    internal val documentTransfers = DocumentTransfers(scope, { activity.service() }) { clientEvent(it, true) }
    private val runtime = ProcessRuntime(context, scope, downloadSettings, launch)
    private val core = CoreRunner(scope, activity, runtime)
    private val catalog = EngineInventory(home, core, activity, pullTaskStore)
    private val transfers = EngineTransfers(context, scope, activity)
    private val registry = ContainerProcesses(catalog, runtime)
    private val pulls = PullCoordinator(scope, pullTaskStore, catalog, core, activity)
    private val imageOps = ImageOperations(scope, catalog, core, activity, transfers) {
        context.getString(R.string.home_archive_changed)
    }

    private val creation = ContainerCreation(scope, catalog, core, activity, createTaskStore)
    private val terminals = TerminalCoordinator(scope, catalog, registry, runtime, activity)
    private val lifecycle = ContainerRuntime(scope, catalog, registry, runtime, activity, terminals, lifecycleSettings, ::upgrading)
    private val upgrades = UpgradeCoordinator(scope, catalog, core, activity, registry, lifecycle, pulls)
    private val configuration = ContainerConfiguration(scope, catalog, registry, lifecycle, core, activity, transfers, lifecycleSettings)
    private val files = ContainerFileOperations(scope, catalog, core, activity, transfers)
    private val archives = ContainerArchives(context, scope, catalog, core, registry, activity, transfers, files)

    private fun upgrading(id: String): Boolean = upgrades.active(id)

    init {
        configuration.recoverCandidateDeletes()
        imageOps.recoverImports()
        refreshAndReconcile()
    }

    // Startup runs before publication. Later rechecks hold both locks throughout.
    private fun refreshAndReconcile() {
        catalog.refreshLocked()
        creation.reconcileCreates()
        archives.recheckRestores()
    }

    suspend fun recheckCreates() = withContext(Dispatchers.IO) {
        catalog.volumeMutex.withLock {
            catalog.inventoryMutex.withLock { refreshAndReconcile() }
        }
    }

    fun activityCount(): Int = registry.count + creation.pendingCount + lifecycle.automation.pendingCount +
        activity.count + core.pendingCount + transfers.transferIo.pendingCount

    val volumes get() = catalog.volumes
    val volumeAuditFailed get() = catalog.volumeAuditFailed
    val images get() = catalog.images
    val containers get() = catalog.containers
    val pullTasks get() = pulls.tasks
    val createTasks get() = creation.createTasks
    val pendingReviews get() = creation.pendingReviews
    val createRecoveryIssues get() = creation.createRecoveryIssues
    internal val restoreReviews get() = archives.restoreReviews
    val upgradeTasks get() = upgrades.upgradeTasks
    val terminalSessions get() = terminals.terminalSessions
    val mappingRootPath get() = configuration.mappingRootPath
    val taskLog get() = activity.taskLog
    val logEntries get() = activity.journal.entries
    val mirrorSources get() = downloadSettings.mirrors
    val ipFamilies get() = downloadSettings.ipFamilies

    fun setIpFamilies(ipv4: Boolean, ipv6: Boolean) {
        downloadSettings.setIpFamilies(ipv4, ipv6)
        activity.journal.append(LogSource.CLIENT, "已更新镜像下载地址族策略")
    }

    fun setMirrorSources(values: List<String>) {
        downloadSettings.setMirrors(values)
        activity.journal.append(LogSource.CLIENT, "已更新镜像加速源")
    }

    fun clientEvent(action: String, failed: Boolean = false) = activity.clientEvent(action, failed)

    private val terminalUiStateDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { NativeTerminalUiState(this) }
    internal val nativeTerminalUiState: NativeTerminalUiState get() = terminalUiStateDelegate.value

    internal var uriInput: (Uri) -> InputStream?
        get() = transfers.uriInput
        set(value) { transfers.uriInput = value }
    internal var uriOutput: (Uri) -> OutputStream?
        get() = transfers.uriOutput
        set(value) { transfers.uriOutput = value }
    internal var terminalInputAckTimeoutMs: Long
        get() = terminals.terminalInputAckTimeoutMs
        set(value) { terminals.terminalInputAckTimeoutMs = value }

    internal fun auditedVolumes(): List<VolumeRecord> = catalog.auditedVolumes()
    fun imageDefaults(id: String): ImageDefaults = catalog.imageDefaults(id)
    fun containerDefaults(id: String): ImageDefaults = catalog.containerDefaults(id)
    fun configuredMounts(id: String): List<VolumeMount> = catalog.configuredMounts(id)

    fun startConfiguredContainers() = lifecycle.automation.startConfiguredContainers()
    internal fun restoreAutomation(boot: Boolean, appLaunch: Boolean = false) =
        lifecycle.automation.restoreAutomation(boot, appLaunch)
    internal fun runScheduledAction(id: String) = lifecycle.automation.runScheduledAction(id)
    internal suspend fun automate(id: String, action: AutomationAction, valid: () -> Boolean): Boolean =
        lifecycle.automation.automate(id, action, valid)
    internal suspend fun setLifecyclePolicy(id: String, policy: ContainerLifecyclePolicy) =
        lifecycle.automation.setLifecyclePolicy(id, policy)
    internal suspend fun saveSchedule(row: ContainerSchedule) = lifecycle.automation.saveSchedule(row)
    internal fun resumeAutomation() = lifecycle.automation.resumeAutomation()
    internal fun pauseAutomation() = lifecycle.automation.pauseAutomation()

    internal fun execProcessCount(): Int = registry.execProcessCount()
    internal fun usageSupervisors(id: String): Map<Process, Int> = registry.usageSupervisors(id)

    suspend fun start(id: String) = lifecycle.start(id)
    suspend fun stop(id: String) = lifecycle.stop(id)
    suspend fun restart(id: String) = lifecycle.restart(id)
    fun logs(id: String): String = lifecycle.logs(id)
    suspend fun exec(id: String, command: List<String>): String = lifecycle.exec(id, command)
    internal fun stopAll() = lifecycle.stopAll()
    internal suspend fun awaitExitCleanup() = lifecycle.awaitExitCleanup()

    suspend fun archiveReviewedTask(row: CreateTask) = creation.archiveReviewedTask(row)
    suspend fun restoreInterruptedTask(row: CreateTask) = creation.restoreInterruptedTask(row)
    fun launchContainerCreate(imageId: String, name: String, cmd: List<String>? = null,
        env: Map<String, String> = emptyMap(), workdir: String? = null,
        ports: List<String>? = null, mounts: List<MountRequest> = emptyList()): String =
        creation.launchContainerCreate(imageId, name, cmd, env, workdir, ports, mounts)
    fun containerCreateTask(taskId: String): CreateTask? = creation.containerCreateTask(taskId)
    suspend fun cancelContainerCreate(taskId: String) = creation.cancelContainerCreate(taskId)
    suspend fun create(imageId: String, name: String, cmd: List<String>? = null,
        env: Map<String, String> = emptyMap(), workdir: String? = null,
        ports: List<String>? = null, mounts: List<MountRequest> = emptyList()): String =
        creation.create(imageId, name, cmd, env, workdir, ports, mounts)

    internal suspend fun previewDeletion(id: String) = configuration.previewDeletion(id)
    suspend fun removeContainer(id: String) = removeContainer(id, null)
    internal suspend fun removeContainer(id: String, cleanup: ContainerDeletion?) =
        configuration.removeContainer(id, cleanup)
    suspend fun update(id: String, cmd: List<String>?, env: Map<String, String>, workdir: String) =
        configuration.update(id, cmd, env, workdir)
    fun listMappingSources(dir: String = "."): List<WorkspaceEntry> = configuration.listMappingSources(dir)
    suspend fun createMappingSource(path: String, kind: MountKind): String =
        configuration.createMappingSource(path, kind)
    suspend fun importMappingFile(uri: Uri, path: String): String = configuration.importMappingFile(uri, path)
    suspend fun importMappingFileStream(input: InputStream, path: String): String =
        configuration.importMappingFileStream(input, path)
    suspend fun setDefaultOpenPort(id: String, port: String?) = configuration.setDefaultOpenPort(id, port)
    internal suspend fun unavailableMappings(id: String): List<VolumeMount> = configuration.unavailableMappings(id)
    internal suspend fun repairMapping(id: String, old: VolumeMount, replacement: String?) =
        configuration.repairMapping(id, old, replacement)
    suspend fun removeVolume(id: String) = configuration.removeVolume(id)
    suspend fun editAndRestart(id: String, cmd: List<String>?, env: Map<String, String>, workdir: String,
        ports: List<String>?, mounts: List<MountRequest>, restart: Boolean, name: String? = null,
        expectedMounts: List<VolumeMount>? = null) =
        configuration.editAndRestart(id, cmd, env, workdir, ports, mounts, restart, name, expectedMounts)
    internal fun previousLaunchSettings(id: String): JSONObject = configuration.previousLaunchSettings(id)
    fun editable(id: String): JSONObject = configuration.editable(id)

    fun enqueuePull(ref: String): String = pulls.enqueue(ref)
    suspend fun pull(ref: String): String = pulls.pull(ref)
    internal suspend fun storageReport(availableBytes: Long): StorageReport = pulls.storageReport(availableBytes)
    internal suspend fun clearDownloadCache(preview: CachePreview): Long = pulls.clearDownloadCache(preview)
    suspend fun resumePull(id: String) = pulls.resume(id)
    suspend fun retryPull(id: String) = pulls.retry(id)
    suspend fun pausePull(id: String) = pulls.pause(id)
    suspend fun removePull(id: String) = pulls.remove(id)

    suspend fun removeImage(id: String) = imageOps.removeImage(id)
    suspend fun importImage(uri: Uri, reference: String? = null): String = imageOps.importImage(uri, reference)
    suspend fun importImageStream(input: InputStream, reference: String? = null): String =
        imageOps.importImageStream(input, reference)
    suspend fun exportImage(id: String, uri: Uri, format: String = "docker") = imageOps.exportImage(id, uri, format)
    suspend fun exportImageStream(id: String, output: OutputStream, format: String = "docker") =
        imageOps.exportImageStream(id, output, format)
    suspend fun refreshImageMetadata(id: String, confirmedArchiveDigest: String? = null) =
        imageOps.refreshImageMetadata(id, confirmedArchiveDigest)

    suspend fun deleteUpgradeTask(id: String) = upgrades.deleteUpgradeTask(id)
    fun enqueueUpgrade(id: String, acknowledgedDataRisk: Boolean, reference: String? = null, imageId: String? = null): String =
        upgrades.enqueueUpgrade(id, acknowledgedDataRisk, reference, imageId)
    suspend fun upgradeContainer(id: String, acknowledgedDataRisk: Boolean, reference: String? = null, imageId: String? = null): String =
        upgrades.upgradeContainer(id, acknowledgedDataRisk, reference, imageId)
    suspend fun rollbackUpgrade(candidateId: String): String = upgrades.rollbackUpgrade(candidateId)

    internal suspend fun cleanupRestore(row: RestoreReview) = archives.cleanupRestore(row)
    internal suspend fun backupContainer(id: String, uri: Uri,
        onProgress: (ContainerTransferProgress) -> Unit = {}, progress: (String) -> Unit = {},
    ) = archives.backupContainer(id, uri, onProgress, progress)
    internal suspend fun backupContainerStream(id: String, output: OutputStream,
        onProgress: (ContainerTransferProgress) -> Unit,
    ) = archives.backupContainerStream(id, output, onProgress)
    internal suspend fun cloneContainer(id: String, name: String,
        onProgress: (ContainerTransferProgress) -> Unit = {}, progress: (String) -> Unit = {},
    ): String = archives.cloneContainer(id, name, onProgress, progress)
    internal suspend fun restoreContainer(uri: Uri, name: String,
        onProgress: (ContainerTransferProgress) -> Unit = {}, progress: (String) -> Unit = {},
    ): String = archives.restoreContainer(uri, name, onProgress, progress)
    internal suspend fun restoreContainerStream(input: InputStream, size: Long, name: String,
        onProgress: (ContainerTransferProgress) -> Unit, onPublished: (String) -> Unit,
    ): String = archives.restoreContainerStream(input, size, name, onProgress, onPublished)
    internal fun requireRestoreNameAvailable(label: String) = archives.requireRestoreNameAvailable(label)

    suspend fun openTerminal(containerId: String, shell: String = "/bin/sh", rows: Int = 24, cols: Int = 80, terminalType: String? = null): String =
        terminals.openTerminal(containerId, shell, rows, cols, terminalType)
    suspend fun sendTerminalInput(sessionId: String, input: String) = terminals.sendTerminalInput(sessionId, input)
    internal suspend fun sendProtectedTerminalLine(sessionId: String, line: String) =
        terminals.sendProtectedTerminalLine(sessionId, line)
    suspend fun resizeTerminal(sessionId: String, rows: Int, cols: Int) =
        terminals.resizeTerminal(sessionId, rows, cols)
    suspend fun readTerminalOutput(sessionId: String, afterSequence: Long = 0, maxBytes: Int = 65536): TerminalOutput =
        terminals.readTerminalOutput(sessionId, afterSequence, maxBytes)
    suspend fun closeTerminal(sessionId: String) = terminals.closeTerminal(sessionId)

    suspend fun listContainerFiles(id: String, path: String = "/", offset: Int = 0, limit: Int = FILE_LIST_DEFAULT_LIMIT): ContainerFileListing =
        files.listContainerFiles(id, path, offset, limit)
    suspend fun readContainerFile(id: String, path: String, maxBytes: Int = 262144): FileReadResult =
        files.readContainerFile(id, path, maxBytes)
    suspend fun writeContainerFile(id: String, path: String, data: ByteArray, overwrite: Boolean = false, expectedSha256: String? = null) =
        files.writeContainerFile(id, path, data, overwrite, expectedSha256)
    suspend fun importContainerFile(id: String, path: String, uri: Uri, overwrite: Boolean = false) =
        files.importContainerFile(id, path, uri, overwrite)
    suspend fun exportContainerFile(id: String, path: String, uri: Uri) = files.exportContainerFile(id, path, uri)
    suspend fun createContainerDirectory(id: String, path: String) = files.createContainerDirectory(id, path)
    suspend fun renameContainerPath(id: String, from: String, to: String) = files.renameContainerPath(id, from, to)
    internal suspend fun batchContainerFiles(
        id: String,
        entries: List<ContainerFileEntry>,
        action: BatchAction,
        target: String = "",
        confirmedDelete: Boolean = false,
    ) = files.batchContainerFiles(id, entries, action, target, confirmedDelete)
    suspend fun deleteContainerPath(id: String, path: String, recursive: Boolean = false) =
        files.deleteContainerPath(id, path, recursive)

    internal suspend fun shutdown() = withContext(NonCancellable) {
        // No late pull may escape the snapshot while upgrades and transfers drain.
        pulls.closeRegistration()
        lifecycle.automation.shutdown()
        if (terminalUiStateDelegate.isInitialized()) terminalUiStateDelegate.value.close()
        creation.shutdown()
        upgrades.shutdown()
        documentTransfers.shutdown()
        transfers.transferIo.shutdown()
        pulls.shutdown()
        core.shutdown()
        lifecycle.shutdown()
        scope.cancel()
    }
}
