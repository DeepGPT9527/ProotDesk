package dev.prootdesk

import android.app.TimePickerDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.Segmented
import dev.prootdesk.ui.SectionTitle
import dev.prootdesk.ui.SwitchRow
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.UUID

@Composable
internal fun AutomationSettings(engine: Engine, onError: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val containers by engine.containers.collectAsState()
    val policies by engine.lifecycleSettings.policies.collectAsState()
    val automationPaused by engine.lifecycleSettings.automationPaused.collectAsState()
    val schedules by engine.lifecycleSettings.schedules.collectAsState()
    var saving by remember(engine) { mutableStateOf(false) }
    var selectedId by remember(engine) { mutableStateOf("") }
    var selectedAction by remember { mutableStateOf(AutomationAction.START) }
    var selectedTime by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    fun save(onSuccess: () -> Unit = {}, change: suspend () -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { change() }
                onSuccess()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                onError(context.getString(R.string.automation_save_failed))
            } finally { saving = false }
        }
    }

    SettingsScroll {
        if (!engine.lifecycleSettings.available) {
            Callout(stringResource(R.string.automation_unavailable), tone = Tone.Warn)
            return@SettingsScroll
        }
        if (automationPaused) {
            Panel {
                Callout(stringResource(R.string.notification_automation_paused), tone = Tone.Warn)
                DsButton(stringResource(R.string.automation_resume), {
                    save { engine.resumeAutomation() }
                }, enabled = !saving)
            }
        }
        SectionTitle(stringResource(R.string.automation_containers))
        if (containers.isEmpty()) Panel { Hint(stringResource(R.string.automation_empty)) }
        containers.forEach { container ->
            val policy = policies[container.id] ?: ContainerLifecyclePolicy()
            Panel {
                PanelHeading(container.name)
                SwitchRow(stringResource(R.string.automation_app_start), policy.startOnAppLaunch,
                    { enabled -> save { engine.setLifecyclePolicy(container.id, policy.copy(startOnAppLaunch = enabled)) } }, enabled = !saving,
                    summary = stringResource(R.string.automation_app_start_summary))
                SwitchRow(stringResource(R.string.automation_boot_start), policy.startOnDeviceBoot,
                    { enabled -> save { engine.setLifecyclePolicy(container.id, policy.copy(startOnDeviceBoot = enabled)) } }, enabled = !saving,
                    summary = stringResource(R.string.automation_boot_summary))
                SwitchRow(stringResource(R.string.automation_crash_restart), policy.restartAfterFailure,
                    { enabled -> save { engine.setLifecyclePolicy(container.id, policy.copy(restartAfterFailure = enabled)) } }, enabled = !saving,
                    summary = stringResource(R.string.automation_restart_summary))
                SwitchRow(stringResource(R.string.automation_keep_awake), policy.keepAwakeInBackground,
                    { enabled -> save { engine.setLifecyclePolicy(container.id, policy.copy(keepAwakeInBackground = enabled)) } }, enabled = !saving,
                    summary = stringResource(R.string.automation_awake_summary))
            }
        }

        SectionTitle(stringResource(R.string.automation_schedules))
        if (containers.isNotEmpty()) Panel {
            val selectedContainer = containers.firstOrNull { it.id == selectedId } ?: containers.first()
            PanelHeading(stringResource(R.string.automation_add))
            Segmented(listOf(
                AutomationAction.START to stringResource(R.string.automation_action_start),
                AutomationAction.STOP to stringResource(R.string.automation_action_stop),
                AutomationAction.RESTART to stringResource(R.string.automation_action_restart),
            ), selectedAction, { selectedAction = it }, compact = true)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                containers.forEach { container ->
                    val isSelected = container.id == selectedContainer.id
                    DsButton(container.name, { selectedId = container.id },
                        modifier = Modifier.semantics { selected = isSelected },
                        kind = if (isSelected) ButtonKind.Tonal else ButtonKind.Outline, compact = true)
                }
            }
            DsButton(stringResource(R.string.automation_pick_time), {
                val now = Calendar.getInstance()
                TimePickerDialog(context, { _, hour, minute -> selectedTime = hour to minute },
                    now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE), true).show()
            }, kind = ButtonKind.Outline)
            selectedTime?.let { (hour, minute) ->
                androidx.compose.material3.Text(stringResource(R.string.automation_daily_at, "%02d:%02d".format(hour, minute)), color = Ds.colors.text)
                DsButton(stringResource(R.string.automation_save_schedule), {
                    val action = selectedAction
                    save(onSuccess = { selectedTime = null }) {
                        engine.saveSchedule(ContainerSchedule(UUID.randomUUID().toString(), selectedContainer.id, action, hour, minute))
                    }
                }, enabled = !saving)
            }
            Hint(stringResource(R.string.automation_schedule_summary))
        }
        schedules.forEach { schedule ->
            Panel {
                androidx.compose.material3.Text(stringResource(R.string.automation_daily_at, "%02d:%02d".format(schedule.hour, schedule.minute)), color = Ds.colors.text)
                androidx.compose.material3.Text("${containers.firstOrNull { it.id == schedule.containerId }?.name ?: stringResource(R.string.automation_missing_container)} · " +
                    stringResource(when (schedule.action) {
                        AutomationAction.START -> R.string.automation_action_start
                        AutomationAction.STOP -> R.string.automation_action_stop
                        AutomationAction.RESTART -> R.string.automation_action_restart
                    }), color = Ds.colors.textSecondary)
                SwitchRow(stringResource(R.string.automation_schedule_enabled), schedule.enabled, { enabled ->
                    save { engine.saveSchedule(schedule.copy(enabled = enabled)) }
                }, enabled = !saving)
                DsButton(stringResource(R.string.automation_delete_schedule), {
                    save { engine.lifecycleSettings.removeSchedule(schedule.id) }
                }, kind = ButtonKind.DangerGhost, compact = true, enabled = !saving)
            }
        }
        Callout(stringResource(R.string.automation_safety), tone = Tone.Warn)
    }
}
