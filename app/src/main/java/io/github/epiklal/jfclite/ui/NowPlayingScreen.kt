package io.github.epiklal.jfclite.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Downloading
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.outlined.Lyrics
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.epiklal.jfclite.Graph
import io.github.epiklal.jfclite.R
import io.github.epiklal.jfclite.data.LyricLine
import io.github.epiklal.jfclite.data.formatDuration
import io.github.epiklal.jfclite.remote.RemoteSession
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowPlayingScreen(vm: PlayerViewModel) {
    val play by vm.play.collectAsState()
    val lyrics by vm.lyrics.collectAsState()
    val prefs by vm.prefs.collectAsState()
    val downloaded by vm.downloaded.collectAsState()
    val queue by vm.downloadQueue.collectAsState()
    val track = play.track
    var lyricsMode by rememberSaveable { mutableStateOf(prefs.showLyrics) }
    val swipe = rememberSwipeState()

    // Sehr niedrige Bildschirme (kleines Handy quer): schmalere Titelleiste, damit die Knöpfe passen
    val shortScreen = LocalConfiguration.current.screenHeightDp < 360
    Scaffold(
        topBar = {
            TopAppBar(
                expandedHeight = if (shortScreen) 48.dp else TopAppBarDefaults.TopAppBarExpandedHeight,
                navigationIcon = {
                    IconButton(onClick = { vm.open(Screen.MAIN) }) {
                        Icon(Icons.Default.KeyboardArrowDown, stringResource(R.string.back))
                    }
                },
                title = {
                    val remote = play.remote
                    if (remote == null) {
                        Text(stringResource(R.string.now_playing))
                    } else {
                        // Klar sichtbar, dass die Knöpfe ein anderes Gerät steuern
                        Column {
                            Text(stringResource(R.string.now_playing), maxLines = 1)
                            Text(
                                stringResource(R.string.playing_on, remote.deviceName),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                actions = {
                    if (!Graph.library.isOffline || play.remote != null) DevicesButton(vm, play.remote)
                    // Auf einem anderen Gerät kann auch ein Film laufen: Album und Download nur für eigene Musik
                    if (track != null && (play.remote == null || Graph.library.find(track.id) != null)) {
                        IconButton(onClick = { vm.showAlbum(track) }) { Icon(Icons.Default.Album, stringResource(R.string.show_album)) }
                        when {
                            track.id in downloaded -> Icon(Icons.Default.DownloadDone, null, Modifier.padding(12.dp))
                            track.id in queue.pending -> Icon(Icons.Default.Downloading, null, Modifier.padding(12.dp))
                            !Graph.library.isOffline -> IconButton(onClick = { vm.download(listOf(track)) }) {
                                Icon(Icons.Default.Download, stringResource(R.string.download))
                            }
                        }
                    }
                },
            )
        },
    ) { padding ->
        BoxWithConstraints(
            // Aussparung nur seitlich (quer): oben hält die Titelleiste schon Abstand, sonst doppelt
            Modifier.padding(padding).fillMaxSize().navigationBarsPadding()
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
        ) {
            val width = maxWidth
            val height = maxHeight
            // Kleine Handys quer: kaum 230 dp Höhe, dann Cover und Knöpfe kleiner
            val compact = height < 320.dp
            when {
                track == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.nothing_playing))
                }
                // Querformat: zwei Spalten, sonst bleibt für Songtext oder Cover kaum Höhe
                // (auch auf kleinen Handys, wo neben der Navigationsleiste nur ~520 dp Breite bleiben)
                width > height -> Row(
                    Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = if (compact) 0.dp else 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (lyricsMode) {
                        Column(
                            Modifier.weight(if (compact) 0.5f else 0.45f).fillMaxHeight().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Row(Modifier.trackSwipe(swipe, vm, closable = false), verticalAlignment = Alignment.CenterVertically) {
                                if (prefs.showCover) {
                                    Cover(track, if (compact) 56.dp else 96.dp, corner = 8.dp, px = 300)
                                    Spacer(Modifier.width(16.dp))
                                }
                                TitleBlock(track.title, track.artist, if (compact) "" else track.album, Alignment.Start, titleLines = if (compact) 1 else 2)
                            }
                            Spacer(Modifier.height(if (compact) 0.dp else 8.dp))
                            SeekBar(play, vm::seekTo)
                            Controls(play, vm, lyricsMode, compact) { lyricsMode = !lyricsMode }
                            play.remote?.let { RemoteVolume(it, vm) }
                        }
                        Spacer(Modifier.width(24.dp))
                        Box(Modifier.weight(if (compact) 0.5f else 0.55f).fillMaxHeight().trackSwipe(swipe, vm, closable = true)) {
                            LyricsPane(lyrics, play, vm::seekTo)
                        }
                    } else {
                        if (prefs.showCover) {
                            Box(Modifier.trackSwipe(swipe, vm, closable = true)) {
                                Cover(track, (height - 16.dp).coerceIn(120.dp, width * 0.45f), corner = 12.dp, px = 800)
                            }
                            Spacer(Modifier.width(32.dp))
                        }
                        Column(
                            Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            TitleBlock(
                                track.title, track.artist, if (compact) "" else track.album, Alignment.Start,
                                titleLines = if (compact) 1 else 2,
                                modifier = Modifier.fillMaxWidth().trackSwipe(swipe, vm, closable = false),
                            )
                            Spacer(Modifier.height(if (compact) 4.dp else 16.dp))
                            SeekBar(play, vm::seekTo)
                            Controls(play, vm, lyricsMode, compact) { lyricsMode = !lyricsMode }
                            play.remote?.let { RemoteVolume(it, vm) }
                        }
                    }
                }
                else -> Column(Modifier.fillMaxSize().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (lyricsMode) {
                        Row(
                            Modifier.fillMaxWidth().trackSwipe(swipe, vm, closable = true).padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (prefs.showCover) {
                                Cover(track, 64.dp, px = 200)
                                Spacer(Modifier.width(16.dp))
                            }
                            TitleBlock(track.title, track.artist, track.album, Alignment.Start)
                        }
                        Box(Modifier.weight(1f).fillMaxWidth().trackSwipe(swipe, vm, closable = true)) { LyricsPane(lyrics, play, vm::seekTo) }
                    } else {
                        BoxWithConstraints(
                            Modifier.weight(1f).fillMaxWidth().trackSwipe(swipe, vm, closable = true),
                            contentAlignment = Alignment.Center,
                        ) {
                            val side = minOf(maxWidth, maxHeight - 96.dp).coerceAtLeast(120.dp)
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                if (prefs.showCover) Cover(track, side, corner = 12.dp, px = 800)
                                Spacer(Modifier.height(20.dp))
                                TitleBlock(track.title, track.artist, track.album, Alignment.CenterHorizontally)
                            }
                        }
                    }
                    SeekBar(play, vm::seekTo)
                    Controls(play, vm, lyricsMode) { lyricsMode = !lyricsMode }
                    play.remote?.let { RemoteVolume(it, vm) }
                }
            }
        }
    }
}

/**
 * Fläche, auf der Wischen nach links/rechts den Titel wechselt. Mit [closable] schließt
 * Wischen nach unten den Bildschirm; nicht in scrollbaren Spalten, dort gehört die
 * senkrechte Bewegung dem Scrollen.
 */
@Composable
private fun Modifier.trackSwipe(swipe: SwipeState, vm: PlayerViewModel, closable: Boolean): Modifier =
    swipeGestures(
        swipe,
        onNext = vm::next,
        onPrevious = vm::previousTrack,
        onSwipeDown = if (closable) ({ vm.open(Screen.MAIN) }) else null,
    ).swipeOffset(swipe, vertical = closable)

@Composable
private fun BoxScope.LyricsPane(lyrics: List<LyricLine>?, play: PlayState, onSeek: (Long) -> Unit) {
    when {
        lyrics == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
        lyrics.isEmpty() -> Text(
            stringResource(R.string.no_lyrics),
            Modifier.align(Alignment.Center),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        else -> LyricsView(lyrics, play.positionMs, onSeek)
    }
}

@Composable
private fun Controls(
    play: PlayState,
    vm: PlayerViewModel,
    lyricsMode: Boolean,
    compact: Boolean = false,
    onToggleLyrics: () -> Unit,
) {
    val big = if (compact) 52.dp else 72.dp
    val skip = if (compact) 44.dp else 56.dp
    val small = if (compact) 40.dp else 48.dp
    Row(
        Modifier.fillMaxWidth().padding(vertical = if (compact) 2.dp else 12.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = vm::reshuffle, Modifier.size(small)) { Icon(Icons.Default.Shuffle, stringResource(R.string.reshuffle)) }
        IconButton(onClick = vm::previous, Modifier.size(skip)) {
            Icon(Icons.Default.SkipPrevious, stringResource(R.string.previous), Modifier.size(skip * 0.64f))
        }
        FilledIconButton(onClick = vm::togglePlay, Modifier.size(big)) {
            if (play.buffering && play.playWhenReady) {
                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp, color = MaterialTheme.colorScheme.onPrimary)
            } else if (play.playWhenReady) {
                Icon(Icons.Default.Pause, stringResource(R.string.pause), Modifier.size(big * 0.55f))
            } else {
                Icon(Icons.Default.PlayArrow, stringResource(R.string.play), Modifier.size(big * 0.55f))
            }
        }
        IconButton(onClick = vm::next, Modifier.size(skip)) {
            Icon(Icons.Default.SkipNext, stringResource(R.string.next), Modifier.size(skip * 0.64f))
        }
        IconButton(onClick = onToggleLyrics, Modifier.size(small)) {
            Icon(
                if (lyricsMode) Icons.Filled.Lyrics else Icons.Outlined.Lyrics,
                stringResource(R.string.lyrics),
                tint = if (lyricsMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/** Lautstärke des gesteuerten Geräts (die eigene regeln die Tasten am Handy) */
@Composable
private fun RemoteVolume(remote: RemoteSession, vm: PlayerViewModel) {
    if (!remote.canMute && !(remote.canSetVolume && remote.volume != null)) return
    var dragging by remember { mutableStateOf<Float?>(null) }
    Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (remote.canMute) {
            IconButton(onClick = vm::toggleRemoteMute) {
                if (remote.muted) Icon(Icons.AutoMirrored.Filled.VolumeOff, stringResource(R.string.unmute))
                else Icon(Icons.AutoMirrored.Filled.VolumeUp, stringResource(R.string.mute))
            }
        } else {
            Icon(Icons.AutoMirrored.Filled.VolumeUp, null, Modifier.padding(12.dp))
        }
        val volume = remote.volume
        if (remote.canSetVolume && volume != null) {
            Slider(
                value = dragging ?: (volume / 100f),
                onValueChange = { dragging = it },
                onValueChangeFinished = {
                    dragging?.let { vm.setRemoteVolume((it * 100).roundToInt()) }
                    dragging = null
                },
                modifier = Modifier.weight(1f),
            )
            Text(
                "${((dragging ?: (volume / 100f)) * 100).roundToInt()}",
                Modifier.width(40.dp).padding(start = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.End,
            )
        }
    }
}

@Composable
private fun TitleBlock(
    title: String,
    artist: String,
    album: String,
    align: Alignment.Horizontal,
    titleLines: Int = 2,
    modifier: Modifier = Modifier,
) {
    val textAlign = if (align == Alignment.CenterHorizontally) TextAlign.Center else TextAlign.Start
    Column(modifier, horizontalAlignment = align) {
        Text(
            title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
            maxLines = titleLines, overflow = TextOverflow.Ellipsis, textAlign = textAlign,
        )
        Text(artist, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = textAlign)
        if (album.isNotEmpty()) Text(
            album, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = textAlign,
        )
    }
}

@Composable
private fun SeekBar(play: PlayState, onSeek: (Long) -> Unit) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val duration = play.durationMs.coerceAtLeast(1)
    val value = dragging ?: (play.positionMs.toFloat() / duration).coerceIn(0f, 1f)
    Column(Modifier.fillMaxWidth()) {
        Slider(
            value = value,
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let { onSeek((it * duration).toLong()) }
                dragging = null
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val pos = dragging?.let { (it * duration).toLong() } ?: play.positionMs
            Text(formatDuration(pos), style = MaterialTheme.typography.bodySmall)
            Text(formatDuration(play.durationMs), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Synchronisierte Zeilen: aktuelle hervorgehoben und mittig; Tipp springt hin. */
@Composable
private fun LyricsView(lines: List<LyricLine>, positionMs: Long, onSeek: (Long) -> Unit) {
    val synced = lines.any { it.startMs != null }
    val current = if (synced) lines.indexOfLast { it.startMs != null && it.startMs <= positionMs + 300 } else -1
    val state = rememberLazyListState()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val offset = with(density) { -(maxHeight / 3).roundToPx() }
        LaunchedEffect(current) {
            if (current >= 0) state.animateScrollToItem(current, offset)
        }
        LazyColumn(
            state = state,
            contentPadding = PaddingValues(vertical = maxHeight / 3),
            modifier = Modifier.fillMaxSize(),
        ) {
            itemsIndexed(lines) { i, line ->
                val active = i == current
                val color by animateColorAsState(
                    when {
                        !synced -> MaterialTheme.colorScheme.onSurface
                        active -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    },
                    label = "lyric",
                )
                Text(
                    line.text.ifEmpty { "♪" },
                    color = color,
                    style = if (synced) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier
                        .fillMaxWidth()
                        .let { m -> line.startMs?.let { s -> m.clickable { onSeek(s) } } ?: m }
                        .padding(vertical = if (synced) 8.dp else 2.dp),
                )
            }
        }
    }
}
