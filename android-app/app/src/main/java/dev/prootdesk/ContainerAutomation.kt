package dev.prootdesk

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

/** Schedules opted-in actions and bounded restarts under the same locks as manual actions. */
internal class ContainerAutomation(
    private val scope: CoroutineScope,
    private val catalog: EngineInventory,
    private val activity: EngineActivity,
    private val lifecycleSettings: ContainerLifecycleSettings,
    private val upgrading: (String) -> Boolean,
    private val startLocked: suspend (String) -> Unit,
    private val stopLocked: suspend (String) -> Unit,
) {
    private val launchPoliciesApplied = java.util.concurrent.atomic.AtomicBoolean(false)
    private val automaticRestarts = ConcurrentHashMap<String, Job>()
    private val automaticRestartAttempts = ConcurrentHashMap<String, Int>()
    @Volatile private var automationClosing = false
    /** Apply launch choices once per process, even if Android recreates the Activity. */
    fun startConfiguredContainers() {
        if (!launchPoliciesApplied.compareAndSet(false, true)) return
        scope.launch { restoreAutomation(boot = false, appLaunch = true) }
    }

    private fun knownContainerIds() = catalog.containers.value.mapTo(hashSetOf()) { it.id }

    internal fun restoreAutomation(boot: Boolean, appLaunch: Boolean) {
        runCatching { lifecycleSettings.reconcile(knownContainerIds()) }
            .onFailure { activity.clientEvent("自动化定时任务恢复失败", true) }
        if ((!boot && !appLaunch) || lifecycleSettings.automationPaused.value) return
        val generation = lifecycleSettings.pauseGeneration
        val ids = ContainerLifecyclePolicyRules.startupCandidates(catalog.containers.value, lifecycleSettings.policies.value, boot)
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
                    activity.clientEvent("自动启动容器失败（${error.javaClass.simpleName}）", true)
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
        activity.begin()
        try {
            activity.service(strict = true)
        } catch (error: Exception) {
            activity.end()
            activity.clientEvent("系统未允许启动自动化前台服务（${error.javaClass.simpleName}）", true)
            return
        }
        scope.launch {
            try { work() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { activity.clientEvent("执行自动化任务失败（${error.javaClass.simpleName}）", true) }
        }.invokeOnCompletion {
            activity.end()
            activity.service()
        }
    }

    internal suspend fun automate(id: String, action: AutomationAction, valid: () -> Boolean): Boolean = catalog.lock(id).withLock {
        val row = catalog.containers.value.find { it.id == id } ?: return@withLock false
        fun permitted() = !automationClosing && !lifecycleSettings.automationPaused.value && valid() &&
            !upgrading(id) && row.supersededById.isNullOrBlank()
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

    internal suspend fun setLifecyclePolicy(id: String, policy: ContainerLifecyclePolicy) = catalog.lock(id).withLock {
        catalog.requireContainer(id)
        lifecycleSettings.set(id, policy)
        if (!policy.restartAfterFailure) cancelAutomaticRestart(id)
        activity.service()
    }

    internal suspend fun saveSchedule(row: ContainerSchedule) = catalog.lock(row.containerId).withLock {
        catalog.requireContainer(row.containerId)
        lifecycleSettings.saveSchedule(row)
    }

    internal fun resumeAutomation() {
        try { lifecycleSettings.resumeAll(knownContainerIds()) } finally { activity.service() }
    }

    internal fun pauseAutomation() {
        try { lifecycleSettings.pauseAll() }
        catch (_: Exception) { activity.clientEvent("无法持久保存暂停状态或撤销全部闹钟，本次运行仍暂停自动化", true) }
        finally {
            cancelAllAutomaticRestarts()
            activity.service()
        }
    }

    private fun cancelAllAutomaticRestarts() = synchronized(automaticRestarts) {
        automaticRestarts.values.toList().forEach { it.cancel() }
        automaticRestarts.clear()
        automaticRestartAttempts.clear()
    }

    fun cancelAutomaticRestart(id: String) {
        automaticRestartAttempts.remove(id)
        automaticRestarts.remove(id)?.let { it.cancel(); activity.service() }
    }

    /** Caller holds this container's lock throughout registration. */
    fun scheduleAutomaticRestart(id: String, exitCode: Int) {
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
                catalog.lock(id).withLock {
                    if (automationClosing || lifecycleSettings.automationPaused.value ||
                        lifecycleSettings.policies.value[id]?.restartAfterFailure != true ||
                        upgrading(id) || automaticRestarts[id] !== currentCoroutineContext()[Job]) return@withLock
                    val row = catalog.containers.value.firstOrNull { it.id == id } ?: return@withLock
                    if (row.state == Status.STOPPED && row.supersededById.isNullOrBlank()) {
                        try { startLocked(id) }
                        catch (error: CancellationException) { throw error }
                        catch (error: Exception) {
                            activity.clientEvent("容器异常退出后自动重启失败（${error.javaClass.simpleName}）", true)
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
                activity.service()
            }
            job.start()
        }
    }

    val pendingCount get() = automaticRestarts.size

    fun shutdown() {
        automationClosing = true
        cancelAllAutomaticRestarts()
    }
}
