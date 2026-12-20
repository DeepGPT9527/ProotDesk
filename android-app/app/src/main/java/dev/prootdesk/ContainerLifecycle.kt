package dev.prootdesk

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/** Explicitly opt-in startup and recovery preferences for each container. */
internal data class ContainerLifecyclePolicy(
    val startOnAppLaunch: Boolean = false,
    val startOnDeviceBoot: Boolean = false,
    val restartAfterFailure: Boolean = false,
    val keepAwakeInBackground: Boolean = false,
)

private val automationId = Regex("[A-Za-z0-9-]{1,64}")
internal enum class AutomationAction { START, STOP, RESTART }
internal data class ContainerSchedule(
    val id: String,
    val containerId: String,
    val action: AutomationAction,
    val hour: Int,
    val minute: Int,
    val enabled: Boolean = true,
) {
    init {
        require(id.matches(automationId) && containerId.matches(automationId))
        require(hour in 0..23 && minute in 0..59)
    }

    fun nextOccurrence(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val today = now.toLocalDate().atTime(hour, minute)
        val next = today.atZone(zone)
        return (if (next.isAfter(now)) next else today.plusDays(1).atZone(zone)).toInstant().toEpochMilli()
    }
}

private data class LifecycleSnapshot(
    val policies: Map<String, ContainerLifecyclePolicy> = emptyMap(),
    val schedules: List<ContainerSchedule> = emptyList(),
    val paused: Boolean = false,
) {
    fun write(prefs: SharedPreferences): Boolean {
        val policyRows = JSONObject()
        policies.forEach { (id, value) ->
            policyRows.put(id, JSONObject()
                .put("startOnAppLaunch", value.startOnAppLaunch)
                .put("startOnDeviceBoot", value.startOnDeviceBoot)
                .put("restartAfterFailure", value.restartAfterFailure)
                .put("keepAwakeInBackground", value.keepAwakeInBackground))
        }
        val tasks = JSONArray()
        schedules.forEach { row ->
            tasks.put(JSONObject().put("id", row.id).put("containerId", row.containerId)
                .put("action", row.action.name).put("hour", row.hour).put("minute", row.minute).put("enabled", row.enabled))
        }
        return prefs.edit().putString("policies", policyRows.toString())
            .putString("schedules", tasks.toString()).putBoolean("automationPaused", paused).commit()
    }

    companion object {
        fun read(prefs: SharedPreferences): LifecycleSnapshot {
            val json = JSONObject(prefs.getString("policies", "{}") ?: "{}")
            val policies = buildMap {
                json.keys().forEach { id ->
                    require(id.matches(automationId))
                    val value = json.getJSONObject(id)
                    val policy = ContainerLifecyclePolicy(
                        startOnAppLaunch = value.getBoolean("startOnAppLaunch"),
                        startOnDeviceBoot = value.getBoolean("startOnDeviceBoot"),
                        restartAfterFailure = value.getBoolean("restartAfterFailure"),
                        keepAwakeInBackground = value.getBoolean("keepAwakeInBackground"),
                    )
                    if (policy != ContainerLifecyclePolicy()) put(id, policy)
                }
            }
            val rows = JSONArray(prefs.getString("schedules", "[]") ?: "[]")
            val schedules = (0 until rows.length()).map { index ->
                val row = rows.getJSONObject(index)
                ContainerSchedule(row.getString("id"), row.getString("containerId"),
                    AutomationAction.valueOf(row.getString("action")), row.getInt("hour"), row.getInt("minute"), row.getBoolean("enabled"))
            }
            require(schedules.distinctBy { it.id }.size == schedules.size)
            return LifecycleSnapshot(policies, schedules, prefs.getBoolean("automationPaused", false))
        }
    }
}

internal class ContainerLifecycleSettings(
    context: Context,
    private val alarms: ScheduleAlarms = ContainerScheduleAlarms(context),
) {
    private val prefs = runCatching { context.getSharedPreferences("prootdesk-container-lifecycle", Context.MODE_PRIVATE) }.getOrNull()
    private val initial = runCatching { prefs?.let { LifecycleSnapshot.read(it) } }.getOrNull()
    val available = initial != null
    val policies = MutableStateFlow(initial?.policies.orEmpty())
    val schedules = MutableStateFlow(initial?.schedules.orEmpty())
    val automationPaused = MutableStateFlow(initial?.paused ?: true)
    @Volatile var pauseGeneration = 0L
        private set

    private fun snapshot() = LifecycleSnapshot(policies.value, schedules.value, automationPaused.value)

    private fun save(next: LifecycleSnapshot) {
        check(available)
        val store = checkNotNull(prefs)
        try {
            check(next.write(store))
        } catch (error: Exception) {
            // Android can mutate its process-local preferences even when disk commit fails.
            runCatching { snapshot().write(store) }
            throw error
        }
        policies.value = next.policies
        schedules.value = next.schedules
        automationPaused.value = next.paused
    }

    @Synchronized fun pauseAll() {
        // A disk error must not leave background launches enabled for this process.
        automationPaused.value = true
        pauseGeneration++
        try { save(snapshot()) } finally { reconcile(emptySet()) }
    }

    @Synchronized fun resumeAll(knownIds: Set<String>) {
        save(snapshot().copy(paused = false))
        reconcile(knownIds)
    }

    @Synchronized fun set(id: String, policy: ContainerLifecyclePolicy) {
        require(id.matches(automationId))
        val next = if (policy == ContainerLifecyclePolicy()) policies.value - id else policies.value + (id to policy)
        save(snapshot().copy(policies = next))
    }

    @Synchronized fun remove(id: String) {
        val removed = schedules.value.filter { it.containerId == id }
        if (id !in policies.value && removed.isEmpty()) return
        // The container has already been removed. Never retry its tasks in this process.
        policies.value -= id
        schedules.value = schedules.value.filterNot { it.containerId == id }
        try { save(snapshot()) } finally { updateAlarms(removed, emptySet()) }
    }

    fun keepAwakeInBackground(containers: List<ContainerRecord>): Boolean =
        !automationPaused.value && containers.any { it.state == Status.RUNNING && policies.value[it.id]?.keepAwakeInBackground == true }

    @Synchronized fun saveSchedule(schedule: ContainerSchedule) {
        val next = schedules.value.filterNot { it.id == schedule.id } + schedule
        save(snapshot().copy(schedules = next))
        updateAlarms(listOf(schedule), setOf(schedule.containerId))
    }

    @Synchronized fun removeSchedule(id: String) {
        val next = schedules.value.filterNot { it.id == id }
        save(snapshot().copy(schedules = next))
        alarms.cancel(id)
    }

    @Synchronized fun reconcile(knownIds: Set<String>) = updateAlarms(schedules.value, knownIds)

    private fun updateAlarms(rows: List<ContainerSchedule>, knownIds: Set<String>) {
        // Try the rest even if Android rejects one operation.
        var failure: Exception? = null
        rows.forEach { row ->
            try {
                if (row.enabled && !automationPaused.value && row.containerId in knownIds) {
                    alarms.set(row.id, row.nextOccurrence(System.currentTimeMillis()))
                } else alarms.cancel(row.id)
            } catch (error: Exception) {
                failure = error
            }
        }
        failure?.let { throw it }
    }

    @Synchronized fun claim(id: String, knownIds: Set<String>): ContainerSchedule? {
        if (automationPaused.value) return null
        val row = schedules.value.firstOrNull { it.id == id && it.enabled && it.containerId in knownIds } ?: return null
        alarms.set(row.id, row.nextOccurrence(System.currentTimeMillis()))
        return row
    }
}

internal object ContainerLifecyclePolicyRules {
    const val MAX_AUTOMATIC_RESTARTS = 3

    fun startupCandidates(containers: List<ContainerRecord>, policies: Map<String, ContainerLifecyclePolicy>, boot: Boolean): List<String> =
        containers.filter { row ->
            val policy = policies[row.id]
            row.state == Status.STOPPED && row.supersededById.isNullOrBlank() &&
                (if (boot) policy?.startOnDeviceBoot else policy?.startOnAppLaunch) == true
        }.map { it.id }

    fun restartDelayMs(attempt: Int): Long? = when (attempt) {
        1 -> 2_000L
        2 -> 5_000L
        3 -> 15_000L
        else -> null
    }

    fun shouldRestart(exitCode: Int, enabled: Boolean, attempt: Int): Boolean =
        exitCode != 0 && enabled && attempt < MAX_AUTOMATIC_RESTARTS
}

internal interface ScheduleAlarms {
    fun set(id: String, atMs: Long)
    fun cancel(id: String)
}

/** One-shot wall-clock alarms are re-armed after every occurrence and after boot. */
private class ContainerScheduleAlarms(private val context: Context) : ScheduleAlarms {
    private fun intent(id: String) = Intent(context, ContainerScheduleReceiver::class.java)
        .setAction(ContainerScheduleReceiver.ACTION_RUN)
        .setData(Uri.parse("prootdesk://schedule/$id"))
        .putExtra(ContainerScheduleReceiver.EXTRA_SCHEDULE, id)

    override fun set(id: String, atMs: Long) {
        val pending = PendingIntent.getBroadcast(context, id.hashCode(), intent(id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        context.getSystemService(AlarmManager::class.java).set(AlarmManager.RTC_WAKEUP, atMs, pending)
    }

    override fun cancel(id: String) {
        PendingIntent.getBroadcast(context, id.hashCode(), intent(id), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            ?.let { context.getSystemService(AlarmManager::class.java).cancel(it) }
    }
}
