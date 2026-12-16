package dev.prootdesk

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.FullScreenPage
import dev.prootdesk.ui.Hairline
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.SectionTitle
import dev.prootdesk.ui.SettingRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

internal data class LicenseDocument(@StringRes val title: Int, val path: String)

internal val licenseGroups = listOf(
    R.string.licenses_project to listOf(
        LicenseDocument(R.string.licenses_mit, "licenses/LICENSE-ProotDesk.txt"),
        LicenseDocument(R.string.licenses_notices, "licenses/THIRD_PARTY_NOTICES.txt"),
    ),
    R.string.licenses_runtime to listOf(
        LicenseDocument(R.string.licenses_proot, "licenses/COPYING-PRoot.txt"),
        LicenseDocument(R.string.licenses_talloc, "licenses/LICENSE-talloc.txt"),
        LicenseDocument(R.string.licenses_gpl, "licenses/GPL-3.0.txt"),
        LicenseDocument(R.string.licenses_shmem, "licenses/LICENSE-libandroid-shmem.txt"),
        LicenseDocument(R.string.licenses_go, "licenses/LICENSE-Go.txt"),
        LicenseDocument(R.string.licenses_go_modules, "licenses/go-modules.txt"),
    ),
    R.string.licenses_android to listOf(
        LicenseDocument(R.string.licenses_classpath, "licenses/android-runtime.txt"),
        LicenseDocument(R.string.licenses_apache, "licenses/Apache-2.0.txt"),
        LicenseDocument(R.string.licenses_nano, "licenses/LICENSE-NanoHTTPD.txt"),
    ),
    R.string.licenses_assets to listOf(
        LicenseDocument(R.string.licenses_font, "licenses/OFL-JetBrainsMono.txt"),
        LicenseDocument(R.string.licenses_icons, "licenses/LICENSE-lucide.txt"),
        LicenseDocument(R.string.licenses_legacy, "terminal/THIRD-PARTY-NOTICES.txt"),
        LicenseDocument(R.string.licenses_xterm, "terminal/LICENSE-xterm.txt"),
        LicenseDocument(R.string.licenses_fit, "terminal/LICENSE-addon-fit.txt"),
    ),
)

@Composable
internal fun LicenseScreen() {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    SettingsScroll {
        for ((section, documents) in licenseGroups) {
            SectionTitle(stringResource(section))
            Panel(padding = PaddingValues(0.dp)) {
                documents.forEachIndexed { index, document ->
                    if (index > 0) Hairline()
                    SettingRow(DsIcons.FileText, stringResource(document.title), { selected = document.path })
                }
            }
        }
    }
    val document = licenseGroups.firstNotNullOfOrNull { (_, docs) -> docs.firstOrNull { it.path == selected } }
    if (document != null) LicenseReader(document, onClose = { selected = null })
}

@Composable
private fun LicenseReader(document: LicenseDocument, onClose: () -> Unit) {
    val assets = LocalContext.current.assets
    val failure = stringResource(R.string.licenses_failed)
    // Keep long notices off the main thread and only lay out the visible part.
    val chunks by produceState<List<String>?>(null, assets, document) {
        value = withContext(Dispatchers.IO) {
            try {
                assets.open(document.path).bufferedReader().use { reader ->
                    reader.lineSequence().chunked(24).map { it.joinToString("\n") }.toList()
                }.ifEmpty { listOf(failure) }
            } catch (_: IOException) {
                listOf(failure)
            }
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        FullScreenPage(title = stringResource(document.title), onBack = onClose, progress = chunks == null) {
            LazyColumn(contentPadding = PaddingValues(Ds.gutter)) {
                items(chunks.orEmpty()) { text ->
                    Text(text, color = Ds.colors.text, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
