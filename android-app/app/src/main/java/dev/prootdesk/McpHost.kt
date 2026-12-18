package dev.prootdesk

import android.content.Context
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Restores only an explicitly remembered listener when the user opens the app. */
class McpHost internal constructor(context: Context, private val engine: Engine,
    private val syncForeground: () -> Unit = { ContainerService.sync(context.applicationContext) }) {
    private val appContext = context.applicationContext
    val access = McpAccessStore(File(appContext.filesDir, "mcp/settings.json"))
    private val transfers = McpTransferStore(File(appContext.filesDir, "mcp/transfers"), onJobChange = { service() })
    private val registry = McpEngineTools(engine, transfers, onActivityChange = { service() })
    private val dispatcher = McpDispatcher(access, registry.tools, serverVersion = BuildConfig.VERSION_NAME,
        onActivityChange = { service() }, audit = { engine.clientEvent(it) })
    val tools: List<McpTool> get() = registry.tools
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: McpHttpServer? = null
    private val mutableRunning = MutableStateFlow(false)
    val running: StateFlow<Boolean> get() = mutableRunning
    private val mutableCleanup = MutableStateFlow(false)
    val cleaningUp: StateFlow<Boolean> get() = mutableCleanup
    private var cleanupJob: Job? = null
    @Volatile private var cleanupFinished = true
    // A policy change can run cleanup even if this host has never started a listener.
    // Only retain an existing foreground request while that cleanup is in progress.
    @Volatile private var foregroundRequested = false
    private fun hasLiveWork() = mutableRunning.value || dispatcher.activeCalls > 0 || registry.activeTransfers > 0
    internal fun needsForeground() = foregroundRequested || hasLiveWork()
    init {
        dispatcher.pauseAdmission()
        access.onChanged { listenerChanged -> if (listenerChanged) stopListener() else cleanupResources() }
        scope.launch { while (isActive) { delay(60_000); transfers.expire() } }
    }
    private fun service() {
        synchronized(this) {
            if (cleanupFinished && mutableCleanup.value && dispatcher.activeCalls == 0 && registry.activeTransfers == 0) {
                mutableCleanup.value = false
                if (mutableRunning.value) dispatcher.resumeAdmission()
            }
            if (!needsForeground()) return
            if (!mutableCleanup.value && !hasLiveWork()) foregroundRequested = false
        }
        runCatching { syncForeground() }.onFailure { engine.clientEvent("MCP foreground service sync failed", true) }
    }
    @Synchronized fun start() {
        check(!mutableCleanup.value && dispatcher.activeCalls == 0) { "MCP cleanup is still pending" }
        if (server != null) return
        check(access.canStart()) { "访问已撤销，请在本机重新保存认证设置" }
        val s = access.currentSettings()
        val next = McpHttpServer(if (s.lan) "0.0.0.0" else "127.0.0.1", s.port, McpHttpGuard(access), dispatcher)
        try {
            next.startLocal(); server = next; mutableRunning.value = true
            // Strict first foreground-service transition: a failed start must not leave a listener exposed.
            syncForeground()
            foregroundRequested = true
            access.setServiceEnabled(true)
            dispatcher.resumeAdmission()
            engine.clientEvent("MCP local listener started")
        } catch (e: Exception) {
            cleanupFinished = false; mutableCleanup.value = true; next.stop(); server = null; mutableRunning.value = false
            cleanupResources(); service(); throw e
        }
    }
    /** Called from the foreground app, never from construction or an Android boot receiver. */
    @Synchronized fun restoreIfEnabled() {
        if (access.currentSettings().autoStartOnOpen && access.canStart() && server == null) start()
    }
    /** Manual stop also disables automatic restart; automatic cleanup uses stopListener directly. */
    @Synchronized fun stop() {
        try { access.saveManualStop() } finally { stopListener() }
    }
    /** Non-suspending: immediate stop/admission denial, then bounded best-effort cleanup in IO scope. */
    @Synchronized private fun stopListener() {
        cleanupFinished = false; mutableCleanup.value = true
        dispatcher.pauseAdmission(); server?.stop(); server = null; mutableRunning.value = false
        cleanupResources(); service()
        engine.clientEvent("MCP listener stopped; submitted writes cannot be undone")
    }
    @Synchronized private fun cleanupResources() {
        cleanupFinished = false; mutableCleanup.value = true; dispatcher.pauseAdmission(); registry.cancelTransfers()
        if (cleanupJob != null) { service(); return }
        cleanupJob = scope.launch {
            try {
                withTimeout(10_000) {
                    if (!dispatcher.awaitQuiescence(3000)) engine.clientEvent("MCP request cancellation still pending", true)
                    registry.closeOwnedTerminals()
                }
            } catch (_: Exception) { engine.clientEvent("MCP resource cleanup may be incomplete", true) }
            finally {
                // Hand off under the same monitor as cleanupResources. A second change during
                // the foreground callback must schedule a new pass, even while this Job is active.
                synchronized(this@McpHost) {
                    cleanupJob = null
                    cleanupFinished = true
                }
                service()
            }
        }
        service()
    }
    /** Release this process's resources without forgetting the user's last successful start. */
    internal suspend fun shutdown() {
        val pending = synchronized(this) { stopListener(); cleanupJob }
        pending?.join()
        scope.coroutineContext.job.cancelAndJoin()
    }
    companion object {
        @Volatile private var instance: McpHost? = null
        internal fun requiresForegroundService(): Boolean = instance?.needsForeground() == true
        /** Read-only foreground-notification status; does not instantiate the host or conflate saved preference with a live listener. */
        internal fun notificationStatus(): McpNotificationStatus = instance?.let { host ->
            ContainerServiceNotification.mcpStatus(host.running.value, host.cleaningUp.value,
                host.dispatcher.activeCalls, host.registry.activeTransfers, host.access.settings.value.autoStartOnOpen)
        } ?: McpNotificationStatus.Stopped
        fun isRunning(): Boolean = instance?.let { it.running.value || it.cleaningUp.value || it.dispatcher.activeCalls > 0 || it.registry.activeTransfers > 0 } == true
        fun get(context: Context, engine: Engine): McpHost = instance ?: synchronized(this) {
            instance ?: McpHost(context.applicationContext, engine).also { instance = it }
        }
    }
}
