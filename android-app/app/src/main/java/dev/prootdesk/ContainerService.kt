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
import androidx.annotation.PluralsRes
import kotlinx.coroutines.*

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

// Android must receive startForeground before a short-lived job may stop the service.
internal class ForegroundRequests {
    private var pending = false
    private var wanted = false

    @Synchronized fun sync(active: Boolean, start: () -> Unit, stop: () -> Unit) {
        wanted = active
        if (pending) return
        if (!active) return stop()
        pending = true
        try {
            start()
        } catch (e: Exception) {
            pending = false
            throw e
        }
    }

    @Synchronized fun promoted(stop: () -> Unit) {
        if (!pending) return
        pending = false
        if (!wanted) stop()
    }
}

class ContainerService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notificationStop = NotificationStop(serviceScope)
    companion object {
        private val requests = ForegroundRequests()

        fun sync(context: android.content.Context) {
            val intent = Intent(context, ContainerService::class.java)
            val active = Engine.get(context).activityCount() > 0 || McpHost.requiresForegroundService()
            requests.sync(active, {
                checkNotNull(context.startForegroundService(intent))
            }, { context.stopService(intent) })
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private var notificationLocales: android.os.LocaleList? = null

    private val languageListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == LANGUAGE_KEY) refreshChannelAndNotification()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        if (Build.VERSION.SDK_INT < 33) languagePreferences().unregisterOnSharedPreferenceChangeListener(languageListener)
        super.onDestroy()
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT < 33) languagePreferences().registerOnSharedPreferenceChangeListener(languageListener)
        refreshChannelAndNotification()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.locales != notificationLocales) refreshChannelAndNotification()
    }

    private fun refreshChannelAndNotification() {
        notificationLocales = resources.configuration.locales
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("containers", withAppLanguage().getString(R.string.notification_channel),
            NotificationManager.IMPORTANCE_LOW))
        val initial = Notification.Builder(this, "containers")
            .setSmallIcon(R.drawable.ic_stat_prootdesk)
            .setContentTitle(withAppLanguage().getString(R.string.notification_channel))
            .setOngoing(true).build()
        // Meet the platform deadline before looking up Engine or collecting the summary.
        promote(initial)
        show()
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
        val content = localized.notificationContent(summary)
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
        if (intent?.action == "stop") {
            val context = applicationContext
            val engine = Engine.get(context)
            notificationStop.request(
                stopMcp = { if (McpHost.isRunning()) McpHost.get(context, engine).stop() },
                stopContainers = { engine.stopAll() },
                report = { engine.clientEvent(it, true) },
            )
        } else {
            show()
            requests.promoted { stopSelfResult(startId) }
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
