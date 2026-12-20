package dev.prootdesk

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsField
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.FullScreenPage
import dev.prootdesk.ui.Hairline
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.SectionTitle
import dev.prootdesk.ui.SettingRow
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class SettingsPage(@StringRes val titleRes: Int) {
    Home(R.string.settings_title), Mcp(R.string.settings_mcp),
    Download(R.string.settings_download), Mapping(R.string.settings_mapping), Storage(R.string.storage_title), Lifecycle(R.string.automation_title),
    Volumes(R.string.settings_volumes), About(R.string.settings_about), Licenses(R.string.licenses_title),
}

/** Heading inside a settings panel. */
@Composable
internal fun PanelHeading(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.semantics { heading() }, color = Ds.colors.text, style = MaterialTheme.typography.titleSmall)
}

@Composable
internal fun SettingsScroll(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Ds.gutter), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

/** Settings is a small tree: a grouped index, and one page per subject. */
@Composable
internal fun SettingsScreen(engine: Engine, uiSettings: UiSettings, version: String, page: SettingsPage,
    onPage: (SettingsPage?) -> Unit, onError: (String) -> Unit, run: (suspend () -> Unit) -> Unit) {
    FullScreenPage(title = stringResource(page.titleRes),
        subtitle = if (page == SettingsPage.Home) stringResource(R.string.settings_version, version) else null,
        backDescription = stringResource(R.string.settings_back),
        onBack = { onPage(if (page == SettingsPage.Home) null else SettingsPage.Home) }) {
        when (page) {
            SettingsPage.Home -> SettingsHome(engine, version, onPage)
            SettingsPage.Mcp -> McpSettings(engine, onError)
            SettingsPage.Download -> SettingsScroll { NetworkSettings(engine, onError); PullCompletionPromptSettings(uiSettings); MirrorSettings(engine, onError) }
            SettingsPage.Mapping -> SettingsScroll { MappingSettings(engine, onError, run) }
            SettingsPage.Storage -> SettingsScroll { StorageManagement(engine, onError) }
            SettingsPage.Lifecycle -> AutomationSettings(engine, onError)
            SettingsPage.Volumes -> SettingsScroll { VolumeSettings(engine, onError) }
            SettingsPage.About -> SettingsScroll { AboutNotes() }
            SettingsPage.Licenses -> LicenseScreen()
        }
    }
}

internal fun settingsMcpHost(load: () -> McpHost): McpHost? =
    try { load() } catch (_: Exception) { null }

@Composable
private fun SettingsHome(engine: Engine, version: String, onPage: (SettingsPage?) -> Unit) {
    val families by engine.ipFamilies.collectAsStateWithLifecycle()
    val mirrors by engine.mirrorSources.collectAsState()
    val volumes by engine.volumes.collectAsStateWithLifecycle()
    SettingsScroll {
        LanguageSettings()
        SectionTitle(stringResource(R.string.settings_connections))
        Panel(padding = PaddingValues(0.dp)) {
            val context = LocalContext.current.applicationContext
            val host = remember(context, engine) { settingsMcpHost { McpHost.get(context, engine) } }
            val title = stringResource(SettingsPage.Mcp.titleRes)
            val openMcp = { onPage(SettingsPage.Mcp) }
            if (host == null) {
                SettingRow(DsIcons.Network, title, openMcp,
                    summary = stringResource(R.string.mcp_settings_unavailable), tone = Tone.Warn)
            } else {
                val mcp by host.access.settings.collectAsState()
                val mcpRunning by host.running.collectAsState()
                val mcpCleaning by host.cleaningUp.collectAsState()
                SettingRow(DsIcons.Network, title, openMcp,
                    summary = settingsMcpSummary(mcpRunning, mcpCleaning, mcp),
                    tone = if (mcpRunning) Tone.Ok else Tone.Neutral)
            }
        }
        SectionTitle(stringResource(R.string.settings_images))
        Panel(padding = PaddingValues(0.dp)) {
            val protocols = listOfNotNull("IPv4".takeIf { families.ipv4 }, "IPv6".takeIf { families.ipv6 }).joinToString(" + ")
            val mirrorSummary = if (mirrors.isEmpty()) stringResource(R.string.settings_no_mirrors)
                else pluralStringResource(R.plurals.settings_mirror_count, mirrors.size, mirrors.size)
            SettingRow(DsIcons.Download, stringResource(SettingsPage.Download.titleRes), { onPage(SettingsPage.Download) },
                summary = stringResource(R.string.settings_download_summary, protocols, mirrorSummary))
        }
        SectionTitle(stringResource(R.string.settings_data))
        Panel(padding = PaddingValues(0.dp)) {
            SettingRow(DsIcons.Zap, stringResource(R.string.automation_title), { onPage(SettingsPage.Lifecycle) },
                summary = stringResource(R.string.automation_summary))
            Hairline()
            SettingRow(DsIcons.HardDrive, stringResource(R.string.storage_title), { onPage(SettingsPage.Storage) },
                summary = stringResource(R.string.storage_summary))
            Hairline()
            SettingRow(DsIcons.FolderTree, stringResource(SettingsPage.Mapping.titleRes), { onPage(SettingsPage.Mapping) },
                summary = stringResource(R.string.settings_mapping_summary))
            Hairline()
            SettingRow(DsIcons.Database, stringResource(SettingsPage.Volumes.titleRes), { onPage(SettingsPage.Volumes) },
                summary = if (volumes.isEmpty()) stringResource(R.string.settings_no_volumes)
                    else pluralStringResource(R.plurals.settings_volume_count, volumes.size, volumes.size))
        }
        SectionTitle(stringResource(R.string.settings_about_section))
        Panel(padding = PaddingValues(0.dp)) {
            SettingRow(DsIcons.ShieldCheck, stringResource(SettingsPage.About.titleRes), { onPage(SettingsPage.About) },
                summary = stringResource(R.string.settings_runtime_summary))
            Hairline()
            SettingRow(DsIcons.ScrollText, stringResource(R.string.licenses_title), { onPage(SettingsPage.Licenses) })
        }
        Text(stringResource(R.string.settings_version_abi, version), Modifier.fillMaxWidth().padding(top = 8.dp), color = Ds.colors.textMuted,
            style = Ds.monoSmall, textAlign = TextAlign.Center)
    }
}

@Composable
private fun settingsMcpSummary(running: Boolean, cleaning: Boolean, settings: McpLocalSettings): String {
    val state = stringResource(when {
        running && cleaning -> R.string.settings_mcp_paused
        running -> R.string.settings_mcp_running
        cleaning -> R.string.settings_mcp_cleaning
        else -> R.string.settings_mcp_stopped
    })
    return when {
        running -> stringResource(if (settings.lan) R.string.settings_mcp_lan else R.string.settings_mcp_local,
            state, settings.port.toString())
        settings.autoStartOnOpen -> stringResource(R.string.settings_mcp_auto_start, state)
        else -> state
    }
}

@Composable
private fun AboutNotes() {
    Info(stringResource(R.string.settings_runtime), stringResource(R.string.settings_runtime_summary))
    Info(stringResource(R.string.settings_network), stringResource(R.string.settings_network_note))
    Info(stringResource(R.string.settings_isolation), stringResource(R.string.settings_isolation_note))
    Info(stringResource(R.string.settings_persistence), stringResource(R.string.settings_persistence_note))
    Info(stringResource(R.string.settings_terminal), stringResource(R.string.settings_terminal_note))
    Info(stringResource(R.string.settings_background), stringResource(R.string.settings_background_note))
    Info(stringResource(R.string.settings_disk), stringResource(R.string.settings_disk_note))
}

@Composable
fun Info(title: String, text: String) {
    Panel(spacing = 6.dp) {
        PanelHeading(title)
        Text(text, color = Ds.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun MirrorSettings(engine: Engine, onError: (String) -> Unit) {
    val context = LocalContext.current
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<Int?>(null) }
    val mirrors by engine.mirrorSources.collectAsState()
    var text by remember(mirrors) { mutableStateOf(mirrors.joinToString("\n")) }
    val scope = rememberCoroutineScope()
    Panel(spacing = 10.dp) {
        HelpHeading(stringResource(R.string.mirror_heading), stringResource(R.string.mirror_hint))
        DsField(text, { text = it; failure = null }, enabled = !saving, label = stringResource(R.string.page_mirror_format),
            placeholder = "mirror.example.com", mono = true, singleLine = false, minLines = 2)
        failure?.let { dev.prootdesk.ui.Callout(stringResource(it), tone = Tone.Danger) }
        DsButton(stringResource(if (saving) R.string.download_saving else R.string.mirror_save), {
            val sources = text.lines()
            saving = true
            failure = null
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { engine.setMirrorSources(sources) }
                    text = engine.mirrorSources.value.joinToString("\n")
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    val reason = when (e) {
                        is IllegalArgumentException, is java.net.URISyntaxException -> R.string.mirror_invalid
                        else -> R.string.mirror_failed
                    }
                    failure = reason
                    if (reason == R.string.mirror_failed) onError(context.getString(reason))
                } finally { saving = false }
            }
        }, icon = DsIcons.Save, enabled = !saving, busy = saving)
    }
}

@Composable
private fun PullCompletionPromptSettings(settings: UiSettings) {
    val context = LocalContext.current
    val enabled by settings.promptCreateAfterPull.collectAsStateWithLifecycle()
    var error by remember(settings) { mutableStateOf<String?>(null) }
    Panel(spacing = 8.dp) {
        HelpHeading(stringResource(R.string.pull_heading), stringResource(R.string.pull_prompt_summary))
        dev.prootdesk.ui.SwitchRow(context.getString(R.string.pull_prompt), enabled, { value ->
            runCatching { settings.setPromptCreateAfterPull(value) }
                .onSuccess { error = null }
                .onFailure { error = context.getString(R.string.pull_prompt_failed) }
        })
        error?.let { dev.prootdesk.ui.Callout(it, tone = Tone.Danger) }
    }
}
