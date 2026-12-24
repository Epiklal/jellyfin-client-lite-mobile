package io.github.epiklal.jfclite.ui

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.epiklal.jfclite.BuildConfig
import io.github.epiklal.jfclite.Graph
import io.github.epiklal.jfclite.R
import io.github.epiklal.jfclite.data.LibraryStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import io.github.epiklal.jfclite.data.Prefs
import io.github.epiklal.jfclite.data.StartMode
import io.github.epiklal.jfclite.data.ThemeMode

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: PlayerViewModel) {
    val prefs by vm.prefs.collectAsState()
    val downloaded by vm.downloaded.collectAsState()
    val status by vm.status.collectAsState()
    val login by Graph.settings.login.collectAsState()
    val ctx = LocalContext.current
    var confirmDelete by remember { mutableStateOf(false) }
    // Zählt alle Dateien durch: nicht im UI-Thread, und während eines Downloads nicht nach jedem Titel
    val used by produceState("…", downloaded.size) {
        if (value != "…") delay(1_000)
        value = withContext(Dispatchers.IO) { Formatter.formatShortFileSize(ctx, Graph.downloads.bytesUsed()) }
    }
    fun set(change: (Prefs) -> Prefs) = Graph.settings.update(change)

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { vm.open(Screen.MAIN) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                },
                title = { Text(stringResource(R.string.settings)) },
            )
        },
    ) { padding ->
        // Auf Tablets nicht über die ganze Breite: Schalter sollen nah am Text bleiben
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 720.dp).fillMaxSize().verticalScroll(rememberScrollState())) {
                Header(stringResource(R.string.settings_playback))
                SwitchRow(stringResource(R.string.settings_autoplay), null, prefs.autoplay) { v -> set { it.copy(autoplay = v) } }
                Text(
                    stringResource(R.string.settings_start_mode),
                    Modifier.padding(start = 16.dp, top = 8.dp),
                    style = MaterialTheme.typography.bodyLarge,
                )
                for ((mode, label) in listOf(StartMode.SHUFFLE to R.string.settings_shuffle, StartMode.SORTED to R.string.settings_sorted)) {
                    RadioRow(stringResource(label), prefs.startMode == mode) { set { it.copy(startMode = mode) } }
                }
                SwitchRow(
                    stringResource(R.string.settings_report),
                    stringResource(R.string.settings_report_summary),
                    prefs.reportPlayback,
                ) { v -> set { it.copy(reportPlayback = v) } }
                SwitchRow(
                    stringResource(R.string.settings_remote),
                    stringResource(R.string.settings_remote_summary),
                    prefs.allowRemoteControl,
                ) { v -> set { it.copy(allowRemoteControl = v) } }

                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Header(stringResource(R.string.settings_appearance))
                Text(
                    stringResource(R.string.settings_theme),
                    Modifier.padding(start = 16.dp, top = 8.dp),
                    style = MaterialTheme.typography.bodyLarge,
                )
                for ((mode, label) in listOf(
                    ThemeMode.SYSTEM to R.string.theme_system,
                    ThemeMode.LIGHT to R.string.theme_light,
                    ThemeMode.DARK to R.string.theme_dark,
                )) {
                    RadioRow(stringResource(label), prefs.themeMode == mode) { set { it.copy(themeMode = mode) } }
                }
                SwitchRow(
                    stringResource(R.string.settings_pure_black),
                    stringResource(R.string.settings_pure_black_summary),
                    prefs.pureBlack,
                    enabled = prefs.isDark(),
                ) { v -> set { it.copy(pureBlack = v) } }
                if (dynamicColorAvailable) {
                    SwitchRow(
                        stringResource(R.string.settings_dynamic_color),
                        stringResource(R.string.settings_dynamic_color_summary),
                        prefs.dynamicColor,
                    ) { v -> set { it.copy(dynamicColor = v) } }
                }
                SwitchRow(stringResource(R.string.settings_show_cover), null, prefs.showCover) { v -> set { it.copy(showCover = v) } }
                SwitchRow(stringResource(R.string.settings_show_lyrics), null, prefs.showLyrics) { v -> set { it.copy(showLyrics = v) } }

                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Header(stringResource(R.string.settings_downloads))
                SwitchRow(stringResource(R.string.settings_wifi_only), null, prefs.downloadOnWifiOnly, onChange = vm::setWifiOnly)
                ClickRow(stringResource(R.string.downloads), stringResource(R.string.settings_storage, downloaded.size, used)) {
                    vm.showDownloads()
                    vm.open(Screen.MAIN)
                }
                if (status == LibraryStatus.Ready) {
                    ClickRow(stringResource(R.string.download_library), stringResource(R.string.download_library_summary)) {
                        vm.showLibrary()
                        vm.open(Screen.MAIN)
                        vm.downloadLibrary()
                    }
                }
                if (downloaded.isNotEmpty()) {
                    ClickRow(stringResource(R.string.settings_delete_all), null) { confirmDelete = true }
                }

                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Header(stringResource(R.string.settings_account))
                login?.let { l ->
                    Text(
                        stringResource(R.string.settings_logged_in, l.userName, l.serverUrl),
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (status !is LibraryStatus.Loading) {
                    ClickRow(stringResource(R.string.settings_reload), null) { vm.reloadLibrary(); vm.open(Screen.MAIN) }
                }
                ClickRow(stringResource(R.string.settings_logout), stringResource(R.string.settings_logout_summary)) { vm.logout() }

                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                ClickRow(
                    stringResource(R.string.settings_language),
                    stringResource(R.string.settings_language_summary, stringResource(R.string.app_name)),
                ) {}
                Text(
                    stringResource(R.string.settings_about, BuildConfig.VERSION_NAME),
                    Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            text = { Text(stringResource(R.string.settings_delete_all_confirm, downloaded.size)) },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; vm.deleteAllDownloads() }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun Header(text: String) {
    Text(
        text,
        Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun SwitchRow(
    title: String,
    summary: String?,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = enabled) { onChange(!checked) }
            .alpha(if (enabled) 1f else 0.38f)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (summary != null) Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun RadioRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, onClick = onClick).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(label)
    }
}

@Composable
private fun ClickRow(title: String, summary: String?, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        if (summary != null) Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
