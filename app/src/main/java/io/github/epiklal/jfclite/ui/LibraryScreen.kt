package io.github.epiklal.jfclite.ui

import android.Manifest
import android.os.Build
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Downloading
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.SubcomposeAsyncImage
import io.github.epiklal.jfclite.Graph
import io.github.epiklal.jfclite.R
import io.github.epiklal.jfclite.data.LibraryStatus
import io.github.epiklal.jfclite.data.Track
import io.github.epiklal.jfclite.data.formatDuration
import io.github.epiklal.jfclite.data.search
import io.github.epiklal.jfclite.remote.RemoteSession

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(vm: PlayerViewModel) {
    val view by vm.view.collectAsState()
    val status by vm.status.collectAsState()
    val tracks by vm.tracks.collectAsState()
    val order by vm.order.collectAsState()
    val play by vm.play.collectAsState()
    val prefs by vm.prefs.collectAsState()
    val downloaded by vm.downloaded.collectAsState()
    val queue by vm.downloadQueue.collectAsState()
    val downloading by vm.downloadsRunning.collectAsState()
    val request by vm.downloadRequest.collectAsState()
    val pending = queue.pending
    val error by vm.playbackError.collectAsState()
    val scrollTick by vm.scrollToCurrent.collectAsState()

    val list: List<Track> = when (val v = view) {
        ListView.Library -> order.ifEmpty { tracks }
        is ListView.Search -> remember(v.query, tracks) { search(tracks, v.query) }
        is ListView.Album -> v.tracks
        ListView.Downloads -> remember(downloaded) { vm.downloadedList() }
    }

    BackHandler(enabled = view != ListView.Library) { vm.showLibrary() }

    // Each view gets its own scroll position, so an album or search result starts at the top
    // instead of inheriting where the library list was.
    val viewKey = when (val v = view) {
        ListView.Library -> "library"
        is ListView.Search -> "search:" + v.query
        is ListView.Album -> "album:" + v.name
        ListView.Downloads -> "downloads"
    }
    val listState = remember(viewKey) { LazyListState() }
    LaunchedEffect(scrollTick, view) {
        val id = play.track?.id ?: return@LaunchedEffect
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return@LaunchedEffect
        val info = listState.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == idx }
        val fullyVisible = item != null && item.offset >= info.viewportStartOffset &&
            item.offset + item.size <= info.viewportEndOffset
        if (!fullyVisible || info.visibleItemsInfo.size < 3) listState.scrollToItem((idx - 2).coerceAtLeast(0))
    }

    request?.let { DownloadDialog(it, prefs.downloadOnWifiOnly, vm) }

    Scaffold(
        topBar = { TopBar(vm, view, list, status, tracks.size, play.remote) },
        bottomBar = {
            if (play.track != null || play.remote != null) MiniPlayer(play, prefs.showCover, vm)
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            when (val s = status) {
                is LibraryStatus.Loading -> {
                    Banner(
                        if (s.total > 0) stringResource(R.string.loading_library_count, s.loaded, s.total)
                        else stringResource(R.string.loading_library),
                    )
                    LinearProgressIndicator(
                        progress = { if (s.total > 0) s.loaded.toFloat() / s.total else 0f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                is LibraryStatus.Offline -> Banner(stringResource(R.string.offline_banner), Icons.Default.CloudOff) {
                    TextButton(onClick = vm::retry) { Text(stringResource(R.string.retry)) }
                }
                else -> {}
            }
            if (pending.isNotEmpty()) {
                val text = stringResource(R.string.downloading, queue.total - pending.size, queue.total) + when {
                    downloading -> ""
                    prefs.downloadOnWifiOnly -> "\n" + stringResource(R.string.download_waiting_wifi)
                    else -> "\n" + stringResource(R.string.download_waiting)
                }
                Banner(text, Icons.Default.Downloading) {
                    TextButton(onClick = vm::cancelDownloads) { Text(stringResource(R.string.cancel)) }
                }
                LinearProgressIndicator(
                    progress = { 1f - pending.size.toFloat() / queue.total },
                    modifier = Modifier.fillMaxWidth(),
                    drawStopIndicator = {},
                    gapSize = 0.dp,
                )
            } else if (queue.failed.isNotEmpty()) {
                Banner(stringResource(R.string.downloads_failed, queue.failed.size), Icons.Default.Download) {
                    if (status !is LibraryStatus.Offline) {
                        TextButton(onClick = vm::retryFailed) { Text(stringResource(R.string.retry)) }
                    }
                    IconButton(onClick = vm::clearFailed) { Icon(Icons.Default.Close, stringResource(R.string.close)) }
                }
            }
            error?.let {
                Banner(it, null) {
                    IconButton(onClick = vm::dismissError) { Icon(Icons.Default.Close, stringResource(R.string.close)) }
                }
            }

            if (list.isEmpty()) {
                val msg = when {
                    view is ListView.Search && (view as ListView.Search).query.isNotBlank() -> stringResource(R.string.search_no_results)
                    view is ListView.Search -> ""
                    view == ListView.Downloads || status is LibraryStatus.Offline -> stringResource(R.string.empty_downloads)
                    status is LibraryStatus.Ready -> stringResource(R.string.empty_library)
                    else -> ""
                }
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(msg, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(list, key = { i, t -> "${t.id}#$i" }) { index, track ->
                        TrackRow(
                            track = track,
                            current = track.id == play.track?.id,
                            playing = play.isPlaying,
                            downloaded = track.id in downloaded,
                            pending = track.id in pending,
                            showCover = prefs.showCover,
                            showAlbumAction = view !is ListView.Album,
                            onClick = { vm.playFrom(list, index) },
                            onShowAlbum = { vm.showAlbum(track) },
                            onDownload = { vm.download(listOf(track)) },
                            onDownloadAlbum = { vm.downloadAlbum(track) },
                            onDelete = { vm.deleteDownload(track) },
                        )
                    }
                }
            }
        }
    }
}

/** Vor großen Downloads: wie viel es ist und ob es auf das Handy passt. */
@Composable
private fun DownloadDialog(request: DownloadRequest, wifiOnly: Boolean, vm: PlayerViewModel) {
    val ctx = LocalContext.current
    // Ohne die Erlaubnis lädt es genauso, nur ohne sichtbare Benachrichtigung
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val free = Formatter.formatShortFileSize(ctx, request.freeBytes)
    val size = when {
        request.bytes != null && !request.fits ->
            stringResource(R.string.download_no_space, Formatter.formatShortFileSize(ctx, request.bytes), free)
        request.bytes != null -> stringResource(R.string.download_size, Formatter.formatShortFileSize(ctx, request.bytes), free)
        request.sizeFailed -> stringResource(R.string.download_size_unknown, free)
        else -> stringResource(R.string.download_size_loading)
    }
    val ready = request.fits && (request.bytes != null || request.sizeFailed)
    AlertDialog(
        onDismissRequest = vm::dismissDownload,
        title = { Text(stringResource(R.string.download_confirm_title, request.tracks.size)) },
        text = { Text(if (wifiOnly && ready) size + "\n\n" + stringResource(R.string.download_wifi_note) else size) },
        confirmButton = {
            TextButton(
                enabled = ready,
                onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    vm.confirmDownload()
                },
            ) { Text(stringResource(R.string.download)) }
        },
        dismissButton = { TextButton(onClick = vm::dismissDownload) { Text(stringResource(R.string.cancel)) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TopBar(
    vm: PlayerViewModel,
    view: ListView,
    list: List<Track>,
    status: LibraryStatus,
    total: Int,
    remote: RemoteSession?,
) {
    var menu by remember { mutableStateOf(false) }
    TopAppBar(
        navigationIcon = {
            if (view != ListView.Library) {
                IconButton(onClick = vm::showLibrary) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
            }
        },
        title = {
            when (view) {
                ListView.Library -> Column {
                    Text(stringResource(R.string.app_name), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (total > 0) Text(
                        stringResource(R.string.library_tracks, total),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is ListView.Search -> {
                    val focus = remember { FocusRequester() }
                    val fm = LocalFocusManager.current
                    TextField(
                        value = view.query,
                        onValueChange = vm::setQuery,
                        placeholder = { Text(stringResource(R.string.search_hint)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { fm.clearFocus() }),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                        ),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    )
                    LaunchedEffect(Unit) { focus.requestFocus() }
                }
                is ListView.Album -> Column {
                    Text(view.name.ifEmpty { stringResource(R.string.unknown_album) }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        list.firstOrNull()?.artist ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                ListView.Downloads -> Text(stringResource(R.string.downloads))
            }
        },
        actions = {
            if (view !is ListView.Search) {
                IconButton(onClick = vm::openSearch) { Icon(Icons.Default.Search, stringResource(R.string.search)) }
            }
            if (view == ListView.Library && status !is LibraryStatus.Offline) {
                IconButton(onClick = vm::reshuffle) { Icon(Icons.Default.Shuffle, stringResource(R.string.reshuffle)) }
            }
            if (status !is LibraryStatus.Offline || remote != null) DevicesButton(vm, remote)
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.more)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    val offline = status is LibraryStatus.Offline
                    if ((view is ListView.Album || (view is ListView.Search && list.isNotEmpty())) && !offline) {
                        DropdownMenuItem(
                            text = { Text(stringResource(if (view is ListView.Album) R.string.download_album else R.string.download_results)) },
                            leadingIcon = { Icon(Icons.Default.Download, null) },
                            onClick = { menu = false; vm.download(list) },
                        )
                    }
                    if (view == ListView.Library && status == LibraryStatus.Ready && total > 0) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.download_library)) },
                            leadingIcon = { Icon(Icons.Default.Download, null) },
                            onClick = { menu = false; vm.downloadLibrary() },
                        )
                    }
                    if (view != ListView.Downloads) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.downloads)) },
                            leadingIcon = { Icon(Icons.Default.DownloadDone, null) },
                            onClick = { menu = false; vm.showDownloads() },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.settings)) },
                        leadingIcon = { Icon(Icons.Default.Settings, null) },
                        onClick = { menu = false; vm.open(Screen.SETTINGS) },
                    )
                }
            }
        },
    )
}

@Composable
private fun Banner(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    action: @Composable () -> Unit = {},
) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(icon, null, Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
            }
            Text(text, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
            action()
        }
    }
}

@Composable
fun Cover(track: Track?, size: Dp, corner: Dp = 6.dp, px: Int = 160) {
    val model = track?.let { Graph.coverModel(it, px) }
    val shape = RoundedCornerShape(corner)
    val placeholder = @Composable {
        Box(
            Modifier.size(size).clip(shape).background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Default.MusicNote, null, Modifier.size(size / 2), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (model == null) {
        placeholder()
    } else {
        SubcomposeAsyncImage(
            model = model,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            loading = { placeholder() },
            error = { placeholder() },
            modifier = Modifier.size(size).clip(shape),
        )
    }
}

@Composable
private fun TrackRow(
    track: Track,
    current: Boolean,
    playing: Boolean,
    downloaded: Boolean,
    pending: Boolean,
    showCover: Boolean,
    showAlbumAction: Boolean,
    onClick: () -> Unit,
    onShowAlbum: () -> Unit,
    onDownload: () -> Unit,
    onDownloadAlbum: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val accent = MaterialTheme.colorScheme.primary
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .background(if (current) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent)
            .padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showCover) {
            Cover(track, 44.dp)
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (current) {
                    Icon(if (playing) Icons.Default.Equalizer else Icons.Default.Pause, null, Modifier.size(16.dp), tint = accent)
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    track.title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (current) accent else MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                if (track.album.isNotEmpty()) "${track.artist} · ${track.album}" else track.artist,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        when {
            downloaded -> Icon(Icons.Default.DownloadDone, null, Modifier.padding(start = 8.dp).size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            pending -> Icon(Icons.Default.Downloading, null, Modifier.padding(start = 8.dp).size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            formatDuration(track.durationMs),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp),
        )
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.more)) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (showAlbumAction) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.show_album)) },
                        leadingIcon = { Icon(Icons.Default.Album, null) },
                        onClick = { menu = false; onShowAlbum() },
                    )
                }
                if (downloaded) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.delete_download)) },
                        leadingIcon = { Icon(Icons.Default.Delete, null) },
                        onClick = { menu = false; onDelete() },
                    )
                } else if (!pending && !Graph.library.isOffline) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.download)) },
                        leadingIcon = { Icon(Icons.Default.Download, null) },
                        onClick = { menu = false; onDownload() },
                    )
                }
                if (!Graph.library.isOffline) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.download_album)) },
                        leadingIcon = { Icon(Icons.Default.Download, null) },
                        onClick = { menu = false; onDownloadAlbum() },
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniPlayer(play: PlayState, showCover: Boolean, vm: PlayerViewModel) {
    val track = play.track
    val remote = play.remote
    val swipe = rememberSwipeState()
    Surface(tonalElevation = 3.dp) {
        Column(Modifier.navigationBarsPadding()) {
            HorizontalDivider()
            LinearProgressIndicator(
                progress = { if (play.durationMs > 0) (play.positionMs.toFloat() / play.durationMs).coerceIn(0f, 1f) else 0f },
                modifier = Modifier.fillMaxWidth().height(2.dp),
                drawStopIndicator = {},
                gapSize = 0.dp,
            )
            if (remote != null) {
                PlayingOnBadge(remote.deviceName, vm::openDevices, Modifier.fillMaxWidth().padding(top = 4.dp))
            }
            // Wischen: links/rechts = nächster/vorheriger Titel, nach oben = "Läuft gerade"
            Row(
                Modifier
                    .fillMaxWidth()
                    .swipeGestures(
                        swipe,
                        onNext = vm::next,
                        onPrevious = vm::previousTrack,
                        onSwipeUp = { vm.open(Screen.NOW_PLAYING) },
                    )
                    .clickable { vm.open(Screen.NOW_PLAYING) }
                    .padding(start = 12.dp, top = if (remote != null) 2.dp else 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Nur Cover und Titel rutschen mit, abgeschnitten an ihrem Rand statt über die Knöpfe
                Row(Modifier.weight(1f).clipToBounds().swipeOffset(swipe), verticalAlignment = Alignment.CenterVertically) {
                    if (showCover) {
                        Cover(track, 44.dp)
                        Spacer(Modifier.width(12.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            track?.title ?: stringResource(R.string.remote_idle),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold,
                        )
                        if (track != null) Text(
                            track.artist, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                IconButton(onClick = vm::togglePlay) {
                    if (play.playWhenReady) Icon(Icons.Default.Pause, stringResource(R.string.pause))
                    else Icon(Icons.Default.PlayArrow, stringResource(R.string.play))
                }
                IconButton(onClick = vm::next, enabled = track != null) { Icon(Icons.Default.SkipNext, stringResource(R.string.next)) }
            }
        }
    }
}
