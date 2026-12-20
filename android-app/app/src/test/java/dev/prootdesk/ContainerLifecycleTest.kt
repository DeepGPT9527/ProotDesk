package dev.prootdesk

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class ContainerLifecycleTest {
    internal class Prefs : SharedPreferences {
        var failCommit = false
        private val values = mutableMapOf<String, String>()
        private inner class Editor(private val values: MutableMap<String, String>) : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, String>()
            private val removed = mutableSetOf<String>()
            override fun putString(key: String, value: String?) = apply { if (value != null) pending[key] = value }
            override fun remove(key: String) = apply { removed += key }
            override fun clear() = apply { values.clear() }
            override fun commit(): Boolean { removed.forEach(values::remove); values.putAll(pending); return !failCommit }
            override fun apply() { commit() }
            override fun putStringSet(key: String, value: Set<String>?) = error("unused")
            override fun putInt(key: String, value: Int) = error("unused")
            override fun putLong(key: String, value: Long) = error("unused")
            override fun putFloat(key: String, value: Float) = error("unused")
            override fun putBoolean(key: String, value: Boolean) = putString(key, value.toString())
        }
        override fun getAll(): Map<String, *> = values.toMap()
        override fun getString(key: String, defValue: String?) = values[key] ?: defValue
        override fun getStringSet(key: String, defValues: Set<String>?) = defValues
        override fun getInt(key: String, defValue: Int) = defValue
        override fun getLong(key: String, defValue: Long) = defValue
        override fun getFloat(key: String, defValue: Float) = defValue
        override fun getBoolean(key: String, defValue: Boolean) = values[key]?.toBooleanStrict() ?: defValue
        override fun contains(key: String) = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor(values)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private class Alarms : ScheduleAlarms {
        val scheduled = mutableMapOf<String, Long>()
        override fun set(id: String, atMs: Long) { scheduled[id] = atMs }
        override fun cancel(id: String) { scheduled.remove(id) }
    }

    private class AppContext : ContextWrapper(null) {
        val prefs = Prefs()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
    }

    @Test fun lifecycleChoicesDefaultOffAndPersistTogether() {
        val context = AppContext()
        val settings = ContainerLifecycleSettings(context)
        assertEquals(emptyMap<String, ContainerLifecyclePolicy>(), settings.policies.value)

        val enabled = ContainerLifecyclePolicy(startOnAppLaunch = true, restartAfterFailure = true)
        settings.set("container-1", enabled)
        assertEquals(enabled, ContainerLifecycleSettings(context).policies.value["container-1"])

        settings.set("container-1", ContainerLifecyclePolicy(restartAfterFailure = true))
        assertEquals(ContainerLifecyclePolicy(restartAfterFailure = true), settings.policies.value["container-1"])
        settings.remove("container-1")
        assertNull(settings.policies.value["container-1"])
    }

    @Test fun appLaunchOnlyStartsExplicitlyEnabledStoppedContainers() {
        val stopped = ContainerRecord("a", "a", "image", "alpine")
        val running = stopped.copy(id = "b", state = Status.RUNNING)
        val optedOut = stopped.copy(id = "c")
        val superseded = stopped.copy(id = "d", supersededById = "a")
        val policies = mapOf("a" to ContainerLifecyclePolicy(startOnAppLaunch = true),
            "b" to ContainerLifecyclePolicy(startOnAppLaunch = true),
            "c" to ContainerLifecyclePolicy(startOnDeviceBoot = true),
            "d" to ContainerLifecyclePolicy(startOnAppLaunch = true, startOnDeviceBoot = true))
        val rows = listOf(stopped, running, optedOut, superseded)
        assertEquals(listOf("a"), ContainerLifecyclePolicyRules.startupCandidates(rows, policies, boot = false))
        assertEquals(listOf("c"), ContainerLifecyclePolicyRules.startupCandidates(rows, policies, boot = true))
        assertTrue(ContainerLifecyclePolicyRules.startupCandidates(rows, emptyMap(), boot = true).isEmpty())
    }

    @Test fun failedWritesNeverConfirmOrRetainUncommittedPolicies() {
        val app = AppContext()
        val alarms = Alarms()
        val settings = ContainerLifecycleSettings(app, alarms)
        val policy = ContainerLifecyclePolicy(startOnDeviceBoot = true)
        app.prefs.failCommit = true
        assertTrue(runCatching { settings.set("a", policy) }.isFailure)
        assertTrue(runCatching { settings.saveSchedule(ContainerSchedule("one", "a", AutomationAction.START, 1, 1)) }.isFailure)
        assertTrue(settings.policies.value.isEmpty())
        assertTrue(settings.schedules.value.isEmpty())
        assertTrue(alarms.scheduled.isEmpty())
        assertTrue(ContainerLifecycleSettings(app).policies.value.isEmpty())
        assertTrue(ContainerLifecycleSettings(app).schedules.value.isEmpty())
        assertTrue(runCatching { settings.pauseAll() }.isFailure)
        assertTrue(settings.automationPaused.value)
        assertTrue(runCatching { settings.resumeAll(setOf("a")) }.isFailure)
        assertTrue(settings.automationPaused.value)
    }

    @Test fun unreadableSettingsArePausedAndCannotOverwriteStoredData() {
        val app = AppContext()
        app.prefs.edit().putString("policies", "{malformed").commit()
        val settings = ContainerLifecycleSettings(app)
        assertFalse(settings.available)
        assertTrue(settings.automationPaused.value)
        assertTrue(runCatching { settings.set("a", ContainerLifecyclePolicy(startOnAppLaunch = true)) }.isFailure)
        assertEquals("{malformed", app.prefs.getString("policies", null))
        val absent = ContainerLifecycleSettings(object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = error("unavailable")
        })
        assertFalse(absent.available)
        assertTrue(runCatching { absent.set("a", ContainerLifecyclePolicy()) }.isFailure)
        absent.remove("unconfigured")
    }

    @Test fun wakeLockRenewsBeforeExpiryAndReleasesOnCancellation() = runBlocking {
        val timeouts = mutableListOf<Long>()
        val delays = mutableListOf<Long>()
        var releases = 0
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            maintainContainerWakeLock(
                acquire = { timeouts += it },
                release = { releases++ },
                wait = { delays += it; if (delays.size == 2) awaitCancellation() },
            )
        }
        assertEquals(listOf(600_000L, 600_000L), timeouts)
        assertEquals(listOf(300_000L, 300_000L), delays)
        assertEquals(0, releases)
        holder.cancelAndJoin()
        assertEquals(1, releases)
    }

    @Test fun failedWakeLockRenewalReleasesPreviousHold() = runBlocking {
        var attempts = 0
        var releases = 0
        val result = runCatching {
            maintainContainerWakeLock(
                acquire = { if (++attempts == 2) throw SecurityException() },
                release = { releases++ },
                wait = {},
            )
        }
        assertTrue(result.exceptionOrNull() is SecurityException)
        assertEquals(2, attempts)
        assertEquals(1, releases)
    }

    @Test fun onlyTheOptedInRunningContainerCanHoldAWakeLock() {
        val app = AppContext()
        val settings = ContainerLifecycleSettings(app)
        val optedIn = ContainerRecord("a", "a", "image", "alpine")
        val other = optedIn.copy(id = "b", state = Status.RUNNING)
        val rows = listOf(optedIn.copy(state = Status.RUNNING), other)
        settings.set("a", ContainerLifecyclePolicy(keepAwakeInBackground = true))
        assertFalse(settings.keepAwakeInBackground(listOf(optedIn, other)))
        assertTrue(settings.keepAwakeInBackground(rows))
        settings.pauseAll()
        assertFalse(settings.keepAwakeInBackground(rows))
        settings.resumeAll(setOf("a", "b"))
        assertTrue(settings.keepAwakeInBackground(rows))
        settings.set("a", ContainerLifecyclePolicy())
        assertFalse(settings.keepAwakeInBackground(rows))
    }

    @Test fun pausePersistsAndDisabledDeletedOrMissingTasksRemainDisarmed() {
        val app = AppContext()
        val alarms = Alarms()
        val first = ContainerLifecycleSettings(app, alarms)
        val row = ContainerSchedule("one", "a", AutomationAction.RESTART, 12, 5)
        val ids = setOf("a", "b")
        first.set("a", ContainerLifecyclePolicy(startOnAppLaunch = true))
        first.saveSchedule(row)
        assertEquals(setOf("one"), alarms.scheduled.keys)
        first.pauseAll()
        assertTrue(alarms.scheduled.isEmpty())
        first.saveSchedule(row.copy(id = "two", containerId = "b"))
        first.saveSchedule(row.copy(id = "missing", containerId = "removed"))
        val settings = ContainerLifecycleSettings(app, alarms)
        assertTrue(settings.automationPaused.value)
        settings.reconcile(ids)
        assertTrue(alarms.scheduled.isEmpty())
        assertNull(settings.claim("one", ids))
        settings.resumeAll(ids)
        assertEquals(setOf("one", "two"), alarms.scheduled.keys)
        alarms.scheduled.remove("one")
        assertEquals(row, settings.claim("one", ids))
        assertTrue("one" in alarms.scheduled)
        assertNull(settings.claim("missing", ids))
        settings.saveSchedule(row.copy(enabled = false))
        assertNull(settings.claim("one", ids))
        assertEquals(setOf("two"), alarms.scheduled.keys)
        settings.saveSchedule(row)
        settings.remove("a")
        assertNull(settings.claim("one", ids))
        assertEquals(setOf("two"), alarms.scheduled.keys)
        settings.removeSchedule("two")
        assertTrue(alarms.scheduled.isEmpty())
        val reopened = ContainerLifecycleSettings(app, alarms)
        assertTrue(reopened.policies.value.isEmpty())
        assertEquals(listOf("missing"), reopened.schedules.value.map { it.id })
        reopened.reconcile(ids)
        assertTrue(alarms.scheduled.isEmpty())
    }

    @Test fun unexpectedNonzeroExitsRetryWithBoundedBackoffOnly() {
        assertEquals(2_000L, ContainerLifecyclePolicyRules.restartDelayMs(1))
        assertEquals(5_000L, ContainerLifecyclePolicyRules.restartDelayMs(2))
        assertEquals(15_000L, ContainerLifecyclePolicyRules.restartDelayMs(3))
        assertNull(ContainerLifecyclePolicyRules.restartDelayMs(4))
        assertTrue(ContainerLifecyclePolicyRules.shouldRestart(137, true, 0))
        assertFalse(ContainerLifecyclePolicyRules.shouldRestart(0, true, 0))
        assertFalse(ContainerLifecyclePolicyRules.shouldRestart(137, false, 0))
        assertFalse(ContainerLifecyclePolicyRules.shouldRestart(137, true, 3))
    }

    @Test fun dailyScheduleUsesLocalTimeAcrossDstAndDoesNotRepeatInTheAutumnOverlap() {
        val zone = ZoneId.of("America/New_York")
        val row = ContainerSchedule("schedule-1", "container-1", AutomationAction.START, 1, 30)
        fun at(value: String) = ZonedDateTime.parse(value).toInstant().toEpochMilli()
        assertEquals(at("2026-11-01T01:30:00-04:00"), row.nextOccurrence(at("2026-11-01T00:30:00-04:00"), zone))
        assertEquals(at("2026-11-02T01:30:00-05:00"), row.nextOccurrence(at("2026-11-01T01:30:00-04:00"), zone))
        val dawn = row.copy(hour = 2)
        assertEquals(at("2026-03-08T03:30:00-04:00"), dawn.nextOccurrence(at("2026-03-08T00:30:00-05:00"), zone))
        assertEquals(at("2026-03-09T02:30:00-04:00"), dawn.nextOccurrence(at("2026-03-08T05:30:00-04:00"), zone))
    }
}
