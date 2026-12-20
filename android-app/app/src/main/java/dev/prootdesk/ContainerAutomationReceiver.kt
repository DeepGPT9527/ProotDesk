package dev.prootdesk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Hand long-running work to the engine and its foreground service. Bound the broadcast
 * even if opening the engine blocks on disk, which a coroutine timeout cannot interrupt. */
private fun BroadcastReceiver.dispatch(context: Context, action: (Engine) -> Unit) {
    val app = context.applicationContext
    val pending = goAsync()
    val main = Handler(Looper.getMainLooper())
    val finished = AtomicBoolean()
    val finish = Runnable { if (finished.compareAndSet(false, true)) runCatching { pending.finish() } }
    main.postDelayed(finish, 7_000)
    CoroutineScope(Dispatchers.IO).launch {
        var engine: Engine? = null
        try {
            engine = Engine.get(app)
            if (finished.get()) engine.clientEvent("自动化广播处理超时", true)
            else action(engine)
        } catch (_: Exception) {
            runCatching { engine?.clientEvent("自动化任务调度失败", true) }
        } finally {
            main.removeCallbacks(finish)
            finish.run()
        }
    }
}

internal class ContainerScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_RUN) return
        val id = intent.getStringExtra(EXTRA_SCHEDULE) ?: return
        dispatch(context) { it.runScheduledAction(id) }
    }

    companion object {
        const val ACTION_RUN = "dev.prootdesk.action.RUN_CONTAINER_SCHEDULE"
        const val EXTRA_SCHEDULE = "scheduleId"
    }
}

internal class DeviceBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) return
        dispatch(context) { it.restoreAutomation(boot = action == Intent.ACTION_BOOT_COMPLETED) }
    }
}
