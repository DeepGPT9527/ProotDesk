package dev.prootdesk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.annotation.PluralsRes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** Invoked on the service thread. Keep slow listener shutdown and settings writes on IO. */
internal class NotificationStop(private val scope: CoroutineScope) {
    private var pending: Job? = null

    fun request(stopMcp: () -> Unit, stopContainers: () -> Unit, report: (String) -> Unit) {
        if (pending?.isCompleted == false) return
        pending = scope.launch(Dispatchers.IO) {
            try {
                stopMcp()
            } catch (_: Exception) {
                runCatching { report("MCP notification stop failed") }
            } finally {
                try { stopContainers() }
                catch (_: Exception) { runCatching { report("Container notification stop failed") } }
            }
        }
    }
}

// A short-lived job must wait for Android to acknowledge startForeground before
// stopping. A delayed callback may only acknowledge the start that issued it.
internal class ForegroundRequests(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    class Request(val id: Long, val issuedAt: Long) {
        private val ready = CountDownLatch(1)
        @Volatile private var successful = false

        fun finish(promoted: Boolean) {
            successful = promoted
            ready.countDown()
        }

        fun awaitPromotion(timeoutMs: Long = PROMOTION_TIMEOUT_MS) {
            if (!ready.await(timeoutMs, TimeUnit.MILLISECONDS)) throw TimeoutException("Foreground promotion timed out")
            check(successful) { "Foreground promotion failed" }
        }
    }

    private var sequence = 0L
    private var pending: Request? = null
    private var wanted = false

    fun sync(active: Boolean, start: () -> Unit, stop: () -> Unit) {
        request(active, { start() }, stop)
    }

    @Synchronized fun request(active: Boolean, start: (Long) -> Unit, stop: () -> Unit): Request? {
        wanted = active
        pending?.let { previous ->
            // A timeout never authorizes an early stop. A new active request can
            // retry if Android never delivered the earlier start command.
            if (!active || now() - previous.issuedAt < PROMOTION_TIMEOUT_MS) return previous
            previous.finish(false)
        }
        if (!active) { stop(); return null }
        val request = Request(++sequence, now())
        pending = request
        try {
            start(request.id)
        } catch (e: Exception) {
            pending = null
            request.finish(false)
            throw e
        }
        return request
    }

    @Synchronized fun promoted(stop: () -> Unit) {
        pending?.let { promoted(it.id, stop) }
    }

    @Synchronized fun promoted(id: Long, stop: () -> Unit) {
        val request = pending ?: return
        if (request.id != id) return
        pending = null
        request.finish(true)
        if (!wanted) stop()
    }

    @Synchronized fun failed(id: Long) {
        val request = pending ?: return
        if (request.id != id) return
        pending = null
        request.finish(false)
    }

    companion object { const val PROMOTION_TIMEOUT_MS = 4_000L }
}

/** Optional notification details must never prevent the initial foreground promotion. */
internal class ForegroundNotification(
    private val initial: () -> Unit,
    private val details: () -> Unit,
    private val report: (String) -> Unit,
) {
    private var active = false

    fun promote(): Boolean {
        if (!active) {
            try { initial(); active = true }
            catch (_: Exception) { runCatching { report("Foreground notification promotion failed") } }
        }
        return active
    }

    fun refresh() {
        if (active) {
            try { details() }
            catch (_: Exception) { runCatching { report("Foreground notification update failed") } }
        }
    }
}

/** The caller cancels this block when the last opted-in container stops.
 * Renew the non-reference-counted lock early, but bound each acquisition in
 * case the service can no longer process policy changes or run cleanup. */
internal suspend fun maintainContainerWakeLock(
    acquire: (Long) -> Unit,
    release: () -> Unit,
    wait: suspend (Long) -> Unit = { delay(it) },
) {
    val timeoutMs = 10 * 60_000L
    try {
        while (currentCoroutineContext().isActive) {
            acquire(timeoutMs)
            wait(timeoutMs / 2)
        }
    } finally {
        release()
    }
}

class ContainerService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notificationStop = NotificationStop(serviceScope)
    private val notification = ForegroundNotification(::initialNotification, ::show, ::report)
    private var wakeLock: PowerManager.WakeLock? = null
    private var automationObserver: Job? = null

    // A second sync() can be coalesced during promotion. Observe the actual running
    // containers as well, so policy edits and stops never depend on another start command.
    private fun observeAutomation(engine: Engine) {
        if (automationObserver != null) return
        val settings = engine.lifecycleSettings
        automationObserver = serviceScope.launch(Dispatchers.Main.immediate) {
            combine(engine.containers, settings.policies, settings.automationPaused) { rows, _, paused ->
                paused to settings.keepAwakeInBackground(rows)
            }.distinctUntilChanged().collectLatest { (_, wanted) ->
                if (!wanted) {
                    notification.refresh()
                    return@collectLatest
                }
                try {
                    val lock = getSystemService(PowerManager::class.java)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ProotDesk:containers").apply {
                            setReferenceCounted(false)
                        }
                    wakeLock = lock
                    maintainContainerWakeLock(
                        acquire = { timeout ->
                            val first = !lock.isHeld
                            lock.acquire(timeout)
                            if (first) notification.refresh()
                        },
                        release = ::releaseWakeLock,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    report("后台保持运行失败")
                    notification.refresh()
                }
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }.onFailure { report("释放 CPU 唤醒锁失败") }
        wakeLock = null
    }

    companion object {
        private const val REQUEST_ID = "foregroundRequest"
        private val requests = ForegroundRequests()

        fun sync(context: android.content.Context) = sync(context, awaitPromotion = false)

        /** Only the first MCP start waits, on the host IO thread, outside the request monitor. */
        internal fun sync(context: android.content.Context, awaitPromotion: Boolean) {
            val intent = Intent(context, ContainerService::class.java)
            val active = Engine.get(context).activityCount() > 0 || McpHost.requiresForegroundService()
            val request = requests.request(active, { id ->
                checkNotNull(context.startForegroundService(intent.putExtra(REQUEST_ID, id)))
            }, { context.stopService(intent) })
            if (awaitPromotion) checkNotNull(request).awaitPromotion()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private var notificationLocales: android.os.LocaleList? = null
    private var localizedChannel = false

    private val languageListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == LANGUAGE_KEY) refreshLanguage()
    }

    private fun report(message: String) {
        serviceScope.launch { runCatching { Engine.get(applicationContext).clientEvent(message, true) } }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        releaseWakeLock()
        if (Build.VERSION.SDK_INT < 33) runCatching { languagePreferences().unregisterOnSharedPreferenceChangeListener(languageListener) }
        super.onDestroy()
    }

    override fun onCreate() {
        super.onCreate()
        // No preferences, Engine initialization, disk writes or summaries before promotion.
        notification.promote()
        if (Build.VERSION.SDK_INT < 33) runCatching {
            languagePreferences().registerOnSharedPreferenceChangeListener(languageListener)
        }.onFailure { report("Notification language registration failed") }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.locales != notificationLocales) refreshLanguage()
    }

    private fun refreshLanguage() {
        runCatching { createChannel(withAppLanguage().getString(R.string.notification_channel)); localizedChannel = true }
            .onFailure { report("Notification language update failed") }
        notification.refresh()
    }

    private fun createChannel(label: String) {
        notificationLocales = resources.configuration.locales
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("containers", label, NotificationManager.IMPORTANCE_LOW))
    }

    private fun initialNotification() {
        val label = getString(R.string.notification_channel)
        createChannel(label)
        val initial = Notification.Builder(this, "containers")
            .setSmallIcon(R.drawable.ic_stat_prootdesk)
            .setContentTitle(label)
            .setOngoing(true).build()
        promote(initial)
    }

    private fun show() {
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 2, Intent(this, ContainerService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val engine = Engine.get(this)
        val summary = ContainerServiceNotification.summary(
            engine.containers.value, engine.pullTasks.value, engine.upgradeTasks.value, McpHost.notificationStatus(), engine.createTasks.value)
        val localized = withAppLanguage().resources
        val content = listOfNotNull(
            localized.notificationContent(summary),
            if (engine.documentTransfers.state.value is DocumentTransfer.Running) localized.getString(R.string.notification_document_transfer) else null,
            if (engine.lifecycleSettings.available && engine.lifecycleSettings.automationPaused.value) localized.getString(R.string.notification_automation_paused) else null,
            if (wakeLock?.isHeld == true)
                localized.getString(R.string.notification_keep_awake) else null,
        ).joinToString("\n")
        val stopLabel = localized.getString(R.string.notification_stop)
        val notification = Notification.Builder(this, "containers")
            .setSmallIcon(R.drawable.ic_stat_prootdesk)
            .setContentTitle(localized.getString(R.string.notification_title))
            .setContentText(content)
            .setStyle(Notification.BigTextStyle().bigText(localized.getString(R.string.notification_expanded, content, stopLabel)))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, stopLabel, stop).build())
            .build()
        promote(notification)
    }

    private fun promote(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getLongExtra(REQUEST_ID, -1L) ?: -1L
        if (!notification.promote()) {
            requests.failed(id)
            runCatching { stopSelfResult(startId) }
            return START_NOT_STICKY
        }
        if (intent?.action == "stop") {
            val context = applicationContext
            notificationStop.request(
                stopMcp = {
                    val engine = Engine.get(context)
                    engine.pauseAutomation()
                    if (McpHost.isRunning()) McpHost.get(context, engine).stop()
                },
                stopContainers = { Engine.get(context).stopAll() },
                report = ::report,
            )
        } else {
            var stopped = false
            requests.promoted(id) {
                stopped = runCatching { stopSelfResult(startId) }.getOrDefault(false)
            }
            if (!stopped) {
                runCatching { observeAutomation(Engine.get(applicationContext)) }
                    .onFailure { report("无法监听容器保活设置") }
                if (localizedChannel) notification.refresh() else refreshLanguage()
            }
        }
        return START_NOT_STICKY
    }
}

private fun Resources.notificationContent(summary: ContainerServiceActivitySummary): String {
    fun quantity(@PluralsRes id: Int, count: Int): String {
        val value = count.coerceAtLeast(0)
        return getQuantityString(id, value, value)
    }
    return buildList {
        add(quantity(R.plurals.notification_running, summary.runningContainers))
        if (summary.transitioningContainers > 0) {
            add(quantity(R.plurals.notification_transitioning, summary.transitioningContainers))
        }
        add(quantity(R.plurals.notification_creates, summary.activeCreates))
        add(quantity(R.plurals.notification_pulls, summary.activePulls))
        add(quantity(R.plurals.notification_upgrades, summary.activeUpgrades))
        add(when (val mcp = summary.mcpStatus) {
            McpNotificationStatus.Running -> getString(R.string.notification_mcp_running)
            McpNotificationStatus.RunningCleaningUp -> getString(R.string.notification_mcp_running_cleanup)
            McpNotificationStatus.StoppedCleaningUp -> getString(R.string.notification_mcp_stopped_cleanup)
            is McpNotificationStatus.ProcessingRequests -> quantity(R.plurals.notification_mcp_processing_requests, mcp.count)
            is McpNotificationStatus.ProcessingArchives -> quantity(R.plurals.notification_mcp_processing_archives, mcp.count)
            is McpNotificationStatus.FinishingRequests -> quantity(R.plurals.notification_mcp_finishing_requests, mcp.count)
            is McpNotificationStatus.FinishingArchives -> quantity(R.plurals.notification_mcp_finishing_archives, mcp.count)
            McpNotificationStatus.StoppedAutoStart -> getString(R.string.notification_mcp_auto_start)
            McpNotificationStatus.Stopped -> getString(R.string.notification_mcp_stopped)
        })
        add(getString(R.string.notification_shared_network))
    }.joinToString(" · ")
}
