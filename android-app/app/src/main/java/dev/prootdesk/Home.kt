package dev.prootdesk

import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsIconButton
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.DsMenuItem
import dev.prootdesk.ui.EmptyState
import dev.prootdesk.ui.Hairline
import dev.prootdesk.ui.IconTile
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.PortJack
import dev.prootdesk.ui.PowerKey
import dev.prootdesk.ui.PowerState
import dev.prootdesk.ui.QuickAction
import dev.prootdesk.ui.Segmented
import dev.prootdesk.ui.StatusLed
import dev.prootdesk.ui.Tag
import dev.prootdesk.ui.Tone

internal fun homeSearchMatches(query: String, vararg values: String): Boolean {
    val needle = query.trim()
    return needle.isEmpty() || values.any { it.contains(needle, ignoreCase = true) }
}

internal enum class HomeImageSort { NAME_ASC, NAME_DESC, ROOTFS_ASC, ROOTFS_DESC, ADDED_ASC, ADDED_DESC, DOWNLOAD_ASC, DOWNLOAD_DESC }

internal fun sortHomeImages(images: List<ImageRecord>, sort: HomeImageSort): List<ImageRecord> = when (sort) {
    HomeImageSort.NAME_ASC -> images.sortedWith(compareBy<ImageRecord> { it.reference.lowercase(java.util.Locale.ROOT) }.thenBy { it.id })
    HomeImageSort.NAME_DESC -> images.sortedWith(compareByDescending<ImageRecord> { it.reference.lowercase(java.util.Locale.ROOT) }.thenBy { it.id })
    HomeImageSort.ADDED_ASC -> images.sortedWith(compareBy<ImageRecord> { it.addedAt == null }.thenBy { it.addedAt }.thenBy { it.id })
    HomeImageSort.ADDED_DESC -> images.sortedWith(compareBy<ImageRecord> { it.addedAt == null }.thenByDescending { it.addedAt }.thenBy { it.id })
    HomeImageSort.DOWNLOAD_ASC -> images.sortedWith(compareBy<ImageRecord> { it.downloadBytes == null }.thenBy { it.downloadBytes }.thenBy { it.id })
    HomeImageSort.DOWNLOAD_DESC -> images.sortedWith(compareBy<ImageRecord> { it.downloadBytes == null }.thenByDescending { it.downloadBytes }.thenBy { it.id })
    HomeImageSort.ROOTFS_ASC -> images.sortedWith(compareBy<ImageRecord> { it.defaults.rootfsBytes == null }.thenBy { it.defaults.rootfsBytes }.thenBy { it.id })
    HomeImageSort.ROOTFS_DESC -> images.sortedWith(compareBy<ImageRecord> { it.defaults.rootfsBytes == null }.thenByDescending { it.defaults.rootfsBytes }.thenBy { it.id })
}

internal fun sortHomeContainers(containers: List<ContainerRecord>): List<ContainerRecord> =
    containers.sortedWith(compareBy<ContainerRecord> { it.state != Status.RUNNING }
        .thenBy { it.name.lowercase(java.util.Locale.ROOT) }.thenBy { it.id })

internal enum class HomeContainerFilter { ALL, RUNNING, STOPPED, ERROR, TRANSITIONAL }
internal enum class HomeImageFilter { ALL, USED, UNUSED }

internal fun filterHomeContainers(containers: List<ContainerRecord>, query: String, filter: HomeContainerFilter = HomeContainerFilter.ALL): List<ContainerRecord> =
    containers.filter { container ->
        homeSearchMatches(query, container.name, container.image, container.id) && when (filter) {
            HomeContainerFilter.ALL -> true
            HomeContainerFilter.RUNNING -> container.state == Status.RUNNING
            HomeContainerFilter.STOPPED -> container.state == Status.STOPPED
            HomeContainerFilter.ERROR -> container.state == Status.ERROR
            HomeContainerFilter.TRANSITIONAL -> container.state == Status.STARTING || container.state == Status.STOPPING
        }
    }

internal fun filterHomeImages(images: List<ImageRecord>, query: String, filter: HomeImageFilter = HomeImageFilter.ALL,
    usedImageIds: Set<String> = emptySet()): List<ImageRecord> = images.filter { image ->
    homeSearchMatches(query, image.id, image.reference, image.digest) && when (filter) {
        HomeImageFilter.ALL -> true
        HomeImageFilter.USED -> image.id in usedImageIds
        HomeImageFilter.UNUSED -> image.id !in usedImageIds
    }
}

internal fun filterHomePulls(pulls: List<PullTask>, query: String): List<PullTask> =
    pulls.filter { homeSearchMatches(query, it.reference) }

/** First tab: the container board and the image shelf behind one two-way switch. */
@Composable
internal fun HomePane(
    engine: Engine, containers: List<ContainerRecord>, images: List<ImageRecord>, pulls: List<PullTask>, upgrades: List<UpgradeTask>,
    imageMode: Boolean, selected: String?, pullActions: Set<String>, imageIoBusy: Boolean,
    onError: (String) -> Unit,
    onPower: (ContainerRecord) -> Unit, onRestart: (ContainerRecord) -> Unit, onTerminal: (ContainerRecord) -> Unit,
    onFiles: (ContainerRecord) -> Unit, onEdit: (ContainerRecord) -> Unit, onContainerLogs: (ContainerRecord) -> Unit,
    onUpgrade: (ContainerRecord) -> Unit, onRollback: (ContainerRecord) -> Unit, onDeleteContainer: (ContainerRecord) -> Unit,
    onUpgradeLogs: (UpgradeTask) -> Unit, onDeleteUpgrade: (UpgradeTask) -> Unit, onSelectContainer: (String) -> Unit,
    onPausePull: (PullTask) -> Unit, onResumePull: (PullTask) -> Unit, onDeletePull: (PullTask) -> Unit, onPullLogs: () -> Unit,
    onCreateFrom: (ImageRecord) -> Unit, onExport: (ImageRecord) -> Unit, onDeleteImage: (ImageRecord) -> Unit,
    onConfirmArchive: (ImageRecord) -> Unit,
    onPull: () -> Unit, onImport: () -> Unit, onNewContainer: () -> Unit,
) {
    // Running containers first; name and ID keep each group stable across inventory refreshes.
    val context = LocalContext.current
    @Suppress("NAME_SHADOWING") val containers = remember(containers) { sortHomeContainers(containers) }
    val appContext = context.applicationContext
    var imageSort by rememberSaveable {
        mutableStateOf(runCatching { HomeImageSort.valueOf(appContext.getSharedPreferences("prootdesk-ui", android.content.Context.MODE_PRIVATE)
            .getString("imageSort", HomeImageSort.NAME_ASC.name)!!) }.getOrDefault(HomeImageSort.NAME_ASC))
    }
    @Suppress("NAME_SHADOWING") val images = remember(images, imageSort) { sortHomeImages(images, imageSort) }
    var containerQuery by rememberSaveable { mutableStateOf("") }
    var imageQuery by rememberSaveable { mutableStateOf("") }
    var containerFilter by rememberSaveable { mutableStateOf(HomeContainerFilter.ALL) }
    var imageFilter by rememberSaveable { mutableStateOf(HomeImageFilter.ALL) }
    val transfers = rememberContainerTransfers(engine, containers, onError) { id ->
        containerFilter = HomeContainerFilter.ALL
        containerQuery = ""
        onSelectContainer(id)
    }
    val containerListState = rememberLazyListState()
    val imageListState = rememberLazyListState()
    val usedImageIds = remember(containers) { containers.mapTo(mutableSetOf()) { it.imageId } }
    val filteredContainers = remember(containers, containerQuery, containerFilter) {
        filterHomeContainers(containers, containerQuery, containerFilter)
    }
    val filteredImages = remember(images, imageQuery, imageFilter, usedImageIds) {
        filterHomeImages(images, imageQuery, imageFilter, usedImageIds)
    }
    val filteredPulls = remember(pulls, imageQuery) { filterHomePulls(pulls, imageQuery) }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            val listPadding = PaddingValues(start = Ds.gutter, end = Ds.gutter, bottom = 96.dp)
            if (imageMode) {
                if (images.isNotEmpty() || pulls.isNotEmpty() || imageQuery.isNotBlank() || imageFilter != HomeImageFilter.ALL) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = Ds.gutter, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Segmented(
                            listOf(HomeImageFilter.ALL to stringResource(R.string.home_all),
                                HomeImageFilter.USED to stringResource(R.string.home_used),
                                HomeImageFilter.UNUSED to stringResource(R.string.home_unused)),
                            imageFilter, { imageFilter = it }, Modifier.weight(2f), compact = true,
                        )
                        CompactSearch(imageQuery, { imageQuery = it }, stringResource(R.string.home_search_images), Modifier.weight(1f))
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = Ds.gutter), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(stringResource(R.string.home_matches, filteredImages.size, images.size), Modifier.weight(1f), color = Ds.colors.textSecondary, style = MaterialTheme.typography.labelSmall)
                        DsIconButton(DsIcons.Import, stringResource(R.string.home_import_image), onImport, enabled = !imageIoBusy)
                        ImageSortMenu(imageSort) { selected ->
                            val saved = runCatching { appContext.getSharedPreferences("prootdesk-ui", android.content.Context.MODE_PRIVATE)
                                .edit().putString("imageSort", selected.name).commit() }.getOrDefault(false)
                            if (saved) imageSort = selected else onError(context.getString(R.string.home_sort_error))
                        }
                    }
                }
                if (images.isEmpty() && pulls.isEmpty() && imageQuery.isBlank() && imageFilter == HomeImageFilter.ALL) EmptyState(DsIcons.Layers, stringResource(R.string.home_empty_images), stringResource(R.string.home_empty_images_help)) {
                    DsButton(stringResource(R.string.home_pull), onPull, icon = DsIcons.Download)
                    DsButton(stringResource(R.string.home_import), onImport, kind = ButtonKind.Outline, icon = DsIcons.Import, enabled = !imageIoBusy)
                } else LazyColumn(state = imageListState, modifier = Modifier.fillMaxSize(), contentPadding = listPadding, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (filteredPulls.isEmpty() && filteredImages.isEmpty() && (imageQuery.isNotBlank() || imageFilter != HomeImageFilter.ALL)) item(key = "image-search-empty") {
                        EmptyState(DsIcons.Search, stringResource(R.string.home_no_image_match), stringResource(R.string.home_image_match_help))
                    }
                    items(filteredPulls, key = { "pull-${it.id}" }) { task ->
                        PullTaskCard(task, onPause = { onPausePull(task) }, onResume = { onResumePull(task) }, onDelete = { onDeletePull(task) },
                            onLogs = onPullLogs, actionBusy = task.id in pullActions)
                    }
                    items(filteredImages, key = { it.id }) { image ->
                        ImageCard(image, imageIoBusy, { onCreateFrom(image) }, { onExport(image) }, { onDeleteImage(image) },
                            { onConfirmArchive(image) })
                    }
                }
            } else {
                if (containers.isNotEmpty() || upgrades.isNotEmpty() || containerQuery.isNotBlank() || containerFilter != HomeContainerFilter.ALL) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = Ds.gutter, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ContainerStatusMenu(containerFilter) { containerFilter = it }
                        CompactSearch(containerQuery, { containerQuery = it }, stringResource(R.string.home_search_containers), Modifier.weight(1f))
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = Ds.gutter), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { FleetSummary(containers) }
                        DsButton(stringResource(R.string.restore_action), transfers.restore, kind = ButtonKind.Ghost, icon = DsIcons.History, compact = true)
                    }
                }
                if (containers.isEmpty() && upgrades.isEmpty() && containerQuery.isBlank() && containerFilter == HomeContainerFilter.ALL) EmptyState(DsIcons.Box, stringResource(R.string.home_empty_containers),
                    if (images.isEmpty()) stringResource(R.string.home_empty_containers_help) else androidx.compose.ui.res.pluralStringResource(R.plurals.home_available, images.size, images.size),
                    modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (images.isEmpty()) DsButton(stringResource(R.string.home_pull), onPull, icon = DsIcons.Download)
                        else DsButton(stringResource(R.string.home_new_container), onNewContainer, icon = DsIcons.Plus)
                        DsButton(stringResource(R.string.restore_title), transfers.restore, kind = ButtonKind.Outline, icon = DsIcons.History)
                    }
                } else LazyColumn(state = containerListState, modifier = Modifier.fillMaxSize(), contentPadding = listPadding, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (filteredContainers.isEmpty() && (containerQuery.isNotBlank() || containerFilter != HomeContainerFilter.ALL)) item(key = "container-search-empty") {
                        EmptyState(DsIcons.Search, stringResource(R.string.home_no_container_match), stringResource(R.string.home_container_match_help))
                    }
                    items(upgrades, key = { "upgrade-${it.id}" }) { task ->
                        UpgradeTaskCard(task, onLogs = { onUpgradeLogs(task) }, onSelect = onSelectContainer, onDelete = { onDeleteUpgrade(task) })
                    }
                    items(filteredContainers, key = { it.id }) { c ->
                        ContainerCard(engine, c, onBackup = { transfers.backup(c) }, onClone = { transfers.clone(c) }, highlighted = c.id == selected, onError = onError, onPower = { onPower(c) }, onRestart = { onRestart(c) },
                            onTerminal = { onTerminal(c) }, onFiles = { onFiles(c) }, onEdit = { onEdit(c) }, onLogs = { onContainerLogs(c) },
                            onUpgrade = { onUpgrade(c) }, onRollback = { onRollback(c) }, onDelete = { onDeleteContainer(c) })
                    }
                }
            }
        }
        val showAction = if (imageMode) images.isNotEmpty() || pulls.isNotEmpty() else containers.isNotEmpty() || upgrades.isNotEmpty()
        if (showAction) Box(Modifier.align(Alignment.BottomEnd).padding(end = Ds.gutter, bottom = 16.dp)) {
            if (imageMode) DsButton(stringResource(R.string.home_pull), onPull, Modifier.shadow(10.dp, Ds.controlShape).heightIn(min = 48.dp), icon = DsIcons.Download)
            else DsButton(stringResource(R.string.home_new_container), onNewContainer, Modifier.shadow(10.dp, Ds.controlShape).heightIn(min = 48.dp), icon = DsIcons.Plus)
        }
    }
}

@Composable
private fun ContainerStatusMenu(selected: HomeContainerFilter, onSelect: (HomeContainerFilter) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val options = listOf(HomeContainerFilter.ALL to stringResource(R.string.home_all), HomeContainerFilter.RUNNING to stringResource(R.string.home_running),
        HomeContainerFilter.STOPPED to stringResource(R.string.home_stopped), HomeContainerFilter.ERROR to stringResource(R.string.home_error), HomeContainerFilter.TRANSITIONAL to stringResource(R.string.home_changing))
    val label = options.first { it.first == selected }.second
    Box {
        Row(Modifier.width(104.dp).heightIn(min = 40.dp).clip(Ds.controlShape)
            .border(1.dp, Ds.colors.border, Ds.controlShape)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.home_status_filter), onClick = { expanded = true })
            .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, Modifier.weight(1f), color = Ds.colors.text, style = MaterialTheme.typography.labelMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(DsIcons.ChevronDown, null, Modifier.size(16.dp), tint = Ds.colors.textSecondary)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (filter, text) ->
                DsMenuItem(text, { expanded = false; onSelect(filter) }, icon = if (filter == selected) DsIcons.Check else null)
            }
        }
    }
}

@Composable
private fun ImageSortMenu(sort: HomeImageSort, onSelect: (HomeImageSort) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    @Composable fun sortLabel(option: HomeImageSort): String = when (option) {
        HomeImageSort.NAME_ASC -> stringResource(R.string.home_name_asc)
        HomeImageSort.NAME_DESC -> stringResource(R.string.home_name_desc)
        HomeImageSort.ADDED_ASC -> stringResource(R.string.home_added_asc)
        HomeImageSort.ADDED_DESC -> stringResource(R.string.home_added_desc)
        HomeImageSort.DOWNLOAD_ASC -> stringResource(R.string.home_download_asc)
        HomeImageSort.DOWNLOAD_DESC -> stringResource(R.string.home_download_desc)
        HomeImageSort.ROOTFS_ASC -> stringResource(R.string.home_size_asc)
        HomeImageSort.ROOTFS_DESC -> stringResource(R.string.home_size_desc)
    }
    Box {
        DsButton(stringResource(R.string.home_sort, sortLabel(sort)), { expanded = true }, kind = ButtonKind.Outline, icon = DsIcons.ListFilter, compact = true)
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            HomeImageSort.values().forEach { option ->
                val text = sortLabel(option)
                DsMenuItem(text, { expanded = false; onSelect(option) },
                    icon = if (option == sort) DsIcons.Check else DsIcons.ListFilter)
            }
        }
    }
}

/** One line that answers "is everything up?" before any card is read. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FleetSummary(containers: List<ContainerRecord>) {
    val colors = Ds.colors
    val running = containers.count { it.state == Status.RUNNING }
    val failed = containers.count { it.state == Status.ERROR }
    val moving = containers.count { it.state == Status.STARTING || it.state == Status.STOPPING }
    val stopped = containers.count { it.state == Status.STOPPED }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        @Composable fun part(count: Int, label: String, color: androidx.compose.ui.graphics.Color, lit: Boolean) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusLed(color, lit = lit, size = 8.dp)
                Text("$label $count", color = colors.textSecondary, style = MaterialTheme.typography.labelMedium)
            }
        }
        part(running, stringResource(R.string.home_running), colors.ok, running > 0)
        if (failed > 0) part(failed, stringResource(R.string.home_error), colors.danger, true)
        if (moving > 0) part(moving, stringResource(R.string.home_changing), colors.warn, true)
        part(stopped, stringResource(R.string.home_stopped), colors.idle, false)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ContainerCard(
    engine: Engine, c: ContainerRecord, onBackup: () -> Unit, onClone: () -> Unit, highlighted: Boolean, onError: (String) -> Unit,
    onPower: () -> Unit, onRestart: () -> Unit, onTerminal: () -> Unit, onFiles: () -> Unit, onEdit: () -> Unit, onLogs: () -> Unit,
    onUpgrade: () -> Unit, onRollback: () -> Unit, onDelete: () -> Unit,
) {
    val colors = Ds.colors
    val opener = rememberContainerOpener(engine, c, onError)
    var menu by remember(c.id) { mutableStateOf(false) }
    var showUsage by rememberSaveable(c.id) { mutableStateOf(false) }
    if (showUsage) ContainerUsageDialog(engine, c) { showUsage = false }
    val running = c.state == Status.RUNNING
    val moving = c.state == Status.STARTING || c.state == Status.STOPPING
    val powerEnabled = (c.state == Status.STOPPED || c.state == Status.ERROR || running) && (c.supersededById == null || running)
    Panel(tone = when { c.state == Status.ERROR -> Tone.Danger; highlighted -> Tone.Accent; else -> null }, padding = PaddingValues(0.dp)) {
        Row(Modifier.padding(start = 12.dp, top = 10.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(c.name, Modifier.weight(1f, fill = false), color = colors.text, style = Ds.monoTitle,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    StatusLine(c.state, c.exitCode)
                }
                ImageReferenceRow(c.image, leadingIcon = true, compact = true, dense = true)
            }
            PowerKey(
                state = when { moving -> PowerState.Busy; running -> PowerState.On; else -> PowerState.Off },
                description = when {
                    running -> stringResource(R.string.home_stop_named, c.name)
                    moving -> stringResource(R.string.home_moving_named, c.name)
                    c.supersededById != null -> stringResource(R.string.home_old_named, c.name)
                    else -> stringResource(R.string.home_start_named, c.name)
                },
                onClick = onPower, enabled = powerEnabled,
            )
        }
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (c.ports.isEmpty()) Tag(stringResource(R.string.home_no_ports), icon = DsIcons.Plug) else c.ports.forEach { PortJack(it) }
                if (c.mounts.isNotEmpty()) Tag(androidx.compose.ui.res.pluralStringResource(R.plurals.home_mounts, c.mounts.size, c.mounts.size), icon = DsIcons.HardDrive)
                Tag(displayBytes(c.imageBytes), icon = DsIcons.Package, mono = true)
                Tag(c.workdir, icon = DsIcons.Folder, mono = true)
            }
            if (c.supersededById != null) Tag(stringResource(R.string.home_old), tone = Tone.Warn, icon = DsIcons.History)
            if (c.upgradeFromId != null) Tag(stringResource(R.string.home_candidate), tone = Tone.Accent, icon = DsIcons.CircleArrowUp)
            c.error?.let { Callout(it, tone = Tone.Danger) }
        }
        Hairline()
        Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
            QuickAction(DsIcons.ExternalLink, if (opener.opening) stringResource(R.string.home_opening) else stringResource(R.string.home_open), { opener.request(false) }, Modifier.weight(1f), enabled = opener.running && !opener.opening)
            QuickAction(DsIcons.SquareTerminal, stringResource(R.string.home_terminal), onTerminal, Modifier.weight(1f), enabled = running)
            QuickAction(DsIcons.Folder, stringResource(R.string.nav_files), onFiles, Modifier.weight(1f), enabled = !moving)
            QuickAction(DsIcons.ScrollText, stringResource(R.string.nav_logs), onLogs, Modifier.weight(1f))
            Box(Modifier.weight(1f)) {
                QuickAction(DsIcons.EllipsisVertical, stringResource(R.string.home_more), { menu = true }, Modifier.fillMaxWidth())
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DsMenuItem(stringResource(R.string.usage_title), { menu = false; showUsage = true }, icon = DsIcons.Cpu, enabled = running)
                    DsMenuItem(stringResource(R.string.home_restart), { menu = false; onRestart() }, icon = DsIcons.RotateCw, enabled = running)
                    DsMenuItem(stringResource(R.string.home_edit), { menu = false; onEdit() }, icon = DsIcons.Pencil, enabled = !moving)
                    DsMenuItem(stringResource(R.string.home_choose_port), { menu = false; opener.request(true) }, icon = DsIcons.Plug, enabled = opener.running && !opener.opening)
                    DsMenuItem(stringResource(R.string.backup_action), { menu = false; onBackup() }, icon = DsIcons.Database, enabled = !moving)
                    DsMenuItem(stringResource(R.string.clone_action), { menu = false; onClone() }, icon = DsIcons.Copy, enabled = c.state == Status.STOPPED)
                    DsMenuItem(stringResource(R.string.home_upgrade), { menu = false; onUpgrade() }, icon = DsIcons.CircleArrowUp, enabled = c.supersededById == null && !moving)
                    if (c.upgradeFromId != null) DsMenuItem(stringResource(R.string.home_rollback), { menu = false; onRollback() }, icon = DsIcons.Undo2)
                    DsMenuItem(stringResource(R.string.home_remove), { menu = false; onDelete() }, icon = DsIcons.Trash2, danger = true)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ImageCard(image: ImageRecord, ioBusy: Boolean, onCreate: () -> Unit, onExport: () -> Unit, onDelete: () -> Unit,
    onConfirmArchive: () -> Unit) {
    val colors = Ds.colors
    val parts = imageRefParts(image.reference)
    Panel(padding = PaddingValues(0.dp)) {
        Row(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            IconTile(DsIcons.Layers, tone = Tone.Accent)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(parts.name, color = colors.text, style = Ds.monoTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                ImageReferenceRow(image.reference, compact = true)
            }
            if (parts.tag.isNotEmpty()) Tag(parts.tag, tone = Tone.Accent, icon = DsIcons.Tag, mono = true)
        }
        FlowRow(Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Tag(stringResource(R.string.home_unpacked, displayBytes(image.defaults.rootfsBytes)), icon = DsIcons.Package, mono = true)
            Tag(stringResource(R.string.home_downloaded, displayBytes(image.downloadBytes)), mono = true)
            Tag(stringResource(R.string.home_added, (image.addedAt?.let { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(it)) } ?: stringResource(R.string.home_unknown))), mono = true)
            Tag(image.defaults.workdir, icon = DsIcons.Folder, mono = true)
            image.defaults.ports.forEach { PortJack(it) }
            if (image.canConfirmArchive) DsButton(stringResource(R.string.home_archive_source), onConfirmArchive,
                kind = ButtonKind.Outline, enabled = !ioBusy, compact = true)
        }
        Hairline()
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            DsButton(stringResource(R.string.home_create), onCreate, kind = ButtonKind.Ghost, icon = DsIcons.Plus, compact = true)
            DsButton(stringResource(R.string.home_export), onExport, kind = ButtonKind.Ghost, icon = DsIcons.Upload, enabled = !ioBusy, compact = true)
            Spacer(Modifier.weight(1f))
            DsIconButton(DsIcons.Trash2, stringResource(R.string.home_delete_image, image.reference), onDelete, tint = colors.danger)
        }
    }
}

/** A selectable image inside the "new container" dialog. */
@Composable
internal fun ImagePickRow(image: ImageRecord, onClick: () -> Unit) {
    val colors = Ds.colors
    Row(
        Modifier.fillMaxWidth().clip(Ds.controlShape).border(1.dp, colors.border, Ds.controlShape).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(DsIcons.Layers, null, Modifier.size(18.dp), tint = colors.accent)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(image.reference, color = colors.text, style = Ds.mono, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(displayBytes(image.defaults.rootfsBytes), color = colors.textMuted, style = Ds.monoSmall)
        }
        Icon(DsIcons.ChevronRight, null, Modifier.size(16.dp), tint = colors.textMuted)
    }
}

/** One-tap starting values for a text field, scrolled sideways when they do not fit. */
@Composable
internal fun SuggestionRow(values: List<String>, enabled: Boolean = true, onPick: (String) -> Unit) {
    val colors = Ds.colors
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        values.forEach { value ->
            Box(Modifier.clip(Ds.chipShape).border(1.dp, colors.border, Ds.chipShape).clickable(enabled = enabled, role = Role.Button) { onPick(value) }
                .heightIn(min = 36.dp).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                Text(value, color = if (enabled) colors.textSecondary else colors.textMuted, style = Ds.monoLabel)
            }
        }
    }
}
