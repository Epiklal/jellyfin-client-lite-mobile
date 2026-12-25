package io.github.epiklal.jfclite.ui

import android.app.Application
import android.content.ComponentName
import android.os.SystemClock
import android.util.LruCache
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import io.github.epiklal.jfclite.Graph
import io.github.epiklal.jfclite.QueueSource
import io.github.epiklal.jfclite.R
import io.github.epiklal.jfclite.data.LibraryStatus
import io.github.epiklal.jfclite.data.LyricLine
import io.github.epiklal.jfclite.data.StartMode
import io.github.epiklal.jfclite.data.Track
import io.github.epiklal.jfclite.data.albumTracks
import io.github.epiklal.jfclite.data.shuffled
import io.github.epiklal.jfclite.data.sortedTracks
import io.github.epiklal.jfclite.download.Downloader
import io.github.epiklal.jfclite.playback.PlaybackService
import io.github.epiklal.jfclite.remote.DeviceList
import io.github.epiklal.jfclite.remote.MAX_PLAY_IDS
import io.github.epiklal.jfclite.remote.RemoteSession
import io.github.epiklal.jfclite.remote.RemoteView
import io.github.epiklal.jfclite.remote.playWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Was die Liste gerade zeigt */
sealed interface ListView {
    data object Library : ListView
    data class Search(val query: String) : ListView
    data class Album(val name: String, val tracks: List<Track>) : ListView
    data object Downloads : ListView
}

enum class Screen { MAIN, NOW_PLAYING, SETTINGS }

data class PlayState(
    val track: Track? = null,
    val isPlaying: Boolean = false,
    val playWhenReady: Boolean = false,
    val buffering: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    /** Gesteuertes Gerät, wenn nicht dieses Handy spielt */
    val remote: RemoteSession? = null,
)

/** Großer Download, der noch bestätigt werden muss */
data class DownloadRequest(
    val tracks: List<Track>,
    /** null = wird noch beim Server erfragt */
    val bytes: Long? = null,
    val freeBytes: Long = 0,
    val sizeFailed: Boolean = false,
) {
    /** Cover, Songtexte und etwas Reserve fürs System mitgerechnet */
    val fits: Boolean get() = bytes == null || bytes + tracks.size * 100_000L + 500_000_000L <= freeBytes
}

class PlayerViewModel(app: Application) : AndroidViewModel(app) {
    private var controller: MediaController? = null
    private val library = Graph.library

    val status: StateFlow<LibraryStatus> = library.status
    val tracks: StateFlow<List<Track>> = library.tracks
    val order: StateFlow<List<Track>> = Graph.order
    val source: StateFlow<QueueSource> = Graph.source
    val prefs = Graph.settings.prefs
    val downloaded = Graph.downloads.tracks
    val downloadQueue = Graph.downloadQueue.state
    val downloadsRunning: StateFlow<Boolean> =
        Downloader.running(app).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** Nachfrage vor einem großen Download, null = keine offen */
    private val _downloadRequest = MutableStateFlow<DownloadRequest?>(null)
    val downloadRequest: StateFlow<DownloadRequest?> = _downloadRequest.asStateFlow()
    private var sizeJob: Job? = null
    val playbackError = Graph.playbackError

    private val _view = MutableStateFlow<ListView>(ListView.Library)
    val view: StateFlow<ListView> = _view.asStateFlow()

    private val _screen = MutableStateFlow(Screen.MAIN)
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    /** Wiedergabe auf diesem Handy */
    private val _play = MutableStateFlow(PlayState())
    val localPlay: StateFlow<PlayState> = _play.asStateFlow()

    /** Anderes Gerät steuern ("Wiedergabe auf ...") */
    private val remote = Graph.remote
    private val _remotePlay = MutableStateFlow<PlayState?>(null)
    val devices: StateFlow<DeviceList> = remote.devices

    /** Was die Oberfläche zeigt: dieses Handy oder das gesteuerte Gerät */
    val play: StateFlow<PlayState> = combine(_play, _remotePlay) { local, remote -> remote ?: local }
        .stateIn(viewModelScope, SharingStarted.Eagerly, PlayState())

    private val _devicesOpen = MutableStateFlow(false)
    val devicesOpen: StateFlow<Boolean> = _devicesOpen.asStateFlow()

    /** null = lädt noch */
    private val _lyrics = MutableStateFlow<List<LyricLine>?>(null)
    val lyrics: StateFlow<List<LyricLine>?> = _lyrics.asStateFlow()
    private val lyricsCache = LruCache<String, List<LyricLine>>(50)
    private var lyricsJob: Job? = null

    /** Einmal hochzählen = Liste soll zum laufenden Titel scrollen */
    private val _scrollToCurrent = MutableStateFlow(0)
    val scrollToCurrent: StateFlow<Int> = _scrollToCurrent.asStateFlow()

    private var positionJob: Job? = null

    init {
        viewModelScope.launch {
            val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
            val c = MediaController.Builder(app, token).buildAsync().await()
            controller = c
            c.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) = refresh()
            })
            refresh()
            // Prozess lief noch, der Dienst nicht mehr: die geladene Liste meldet sich nicht von selbst noch einmal
            if (c.mediaItemCount == 0) library.tracks.value.takeIf { it.isNotEmpty() }?.let(::onLibraryChanged)
            startLibrary()
        }
        // Songtext und Liste folgen dem angezeigten Titel, hier oder auf dem gesteuerten Gerät
        viewModelScope.launch {
            play.map { it.track }.distinctUntilChanged { a, b -> a?.id == b?.id }.collect { track ->
                loadLyrics(track)
                if (_view.value == ListView.Library) _scrollToCurrent.value++
            }
        }
        viewModelScope.launch {
            remote.target.collectLatest { view ->
                if (view == null) {
                    _remotePlay.value = null
                    return@collectLatest
                }
                // Position zwischen zwei Abfragen selbst weiterzählen
                while (true) {
                    _remotePlay.value = view.toPlayState(SystemClock.elapsedRealtime())
                    if (view.session.paused || view.session.track == null) break
                    delay(250)
                }
            }
        }
        viewModelScope.launch {
            remote.lost.collect { name -> toast(getApplication<Application>().getString(R.string.remote_lost, name)) }
        }
        // Bibliothek neu geladen (geändert auf dem Server, offline/online): Warteschlange anpassen
        viewModelScope.launch {
            var last: List<Track>? = null
            library.tracks.collect { list ->
                if (controller != null && list !== last && list.isNotEmpty()) onLibraryChanged(list)
                last = list
            }
        }
    }

    private fun startLibrary() {
        viewModelScope.launch { library.start() }
    }

    fun retry() = startLibrary()

    fun reloadLibrary() {
        viewModelScope.launch { library.reload() }
    }

    private fun onLibraryChanged(list: List<Track>) {
        val c = controller ?: return
        if (c.mediaItemCount == 0) {
            // Erster Start: Reihenfolge nach Einstellung, ggf. sofort abspielen
            val tracks = Graph.newOrder()
            Graph.source.value = if (library.isOffline) QueueSource.Downloads else QueueSource.Library
            setQueue(tracks, 0, 0, Graph.settings.prefs.value.autoplay)
            return
        }
        if (library.isOffline && Graph.source.value != QueueSource.Downloads) {
            // Server weg: nur noch Heruntergeladenes, neu ansetzen statt Stream-Fehler abzuwarten
            Graph.source.value = QueueSource.Downloads
            Graph.playbackError.value = null
            setQueue(Graph.newOrder(), 0, 0, c.playWhenReady)
            return
        }
        if (!library.isOffline && Graph.source.value == QueueSource.Downloads && _view.value != ListView.Downloads) {
            // wieder online: zurück zur ganzen Bibliothek, laufender Titel spielt weiter
            Graph.source.value = QueueSource.Library
            continueInNewOrder()
            return
        }
        if (Graph.order.value.isEmpty()) {
            // Dienst lief schon (App wurde neu geöffnet): Reihenfolge aus der Warteschlange übernehmen
            Graph.order.value = (0 until c.mediaItemCount).mapNotNull { library.find(c.getMediaItemAt(it).mediaId) }
            if (Graph.order.value.size == c.mediaItemCount && Graph.source.value == QueueSource.Library) return
        }
        val byId = list.associateBy { it.id }
        if (Graph.order.value.all { it.id in byId } && Graph.order.value.size == list.size) {
            // Dieselben Titel, vielleicht mit neuen Angaben (korrigierte Tags): Reihenfolge bleibt
            Graph.order.value = Graph.order.value.map { byId.getValue(it.id) }
            return
        }
        // Anderer Inhalt: neue Reihenfolge, laufender Titel spielt weiter
        if (Graph.source.value == QueueSource.Library) continueInNewOrder() else Graph.newOrder()
    }

    /**
     * Neue Reihenfolge der ganzen Bibliothek, ohne den laufenden Titel zu unterbrechen.
     * Gemischt kommt er an den Anfang, damit danach wirklich alles einmal drankommt;
     * sortiert bleibt er an seiner Stelle und es geht dort weiter.
     */
    private fun continueInNewOrder() {
        val sorted = Graph.settings.prefs.value.startMode == StartMode.SORTED
        val list = withCurrentFirst(Graph.newOrder(), keepOrder = sorted)
        Graph.order.value = list
        replaceAroundCurrent(list)
        _scrollToCurrent.value++
    }

    private fun refresh() {
        val c = controller ?: return
        val track = c.currentMediaItem?.mediaId?.let { library.find(it) }
        _play.value = PlayState(
            track = track,
            isPlaying = c.isPlaying,
            playWhenReady = c.playWhenReady,
            buffering = c.playbackState == Player.STATE_BUFFERING,
            positionMs = c.currentPosition,
            durationMs = c.duration.takeIf { it > 0 } ?: track?.durationMs ?: 0,
        )
        if (c.isPlaying && positionJob?.isActive != true) {
            positionJob = viewModelScope.launch {
                while (isActive) {
                    delay(250)
                    val ctl = controller ?: break
                    _play.value = _play.value.copy(positionMs = ctl.currentPosition)
                    if (!ctl.isPlaying) break
                }
            }
        }
    }

    private fun loadLyrics(track: Track?) {
        lyricsJob?.cancel()
        if (track == null) {
            _lyrics.value = emptyList()
            return
        }
        lyricsCache.get(track.id)?.let {
            _lyrics.value = it
            return
        }
        _lyrics.value = null
        lyricsJob = viewModelScope.launch {
            val lines = withContext(Dispatchers.IO) {
                Graph.downloads.loadLyrics(track.id) ?: if (library.isOffline) emptyList() else try {
                    Graph.api.lyrics(track.id)
                } catch (_: Exception) {
                    null
                }
            }
            if (lines != null) lyricsCache.put(track.id, lines)
            _lyrics.value = lines ?: emptyList()
        }
    }

    // --- Warteschlange ---------------------------------------------------

    private fun setQueue(tracks: List<Track>, index: Int, positionMs: Long, play: Boolean) {
        val c = controller ?: return
        if (tracks.isEmpty()) return
        c.setMediaItems(tracks.map { Graph.requestItem(it) }, index.coerceIn(0, tracks.size - 1), positionMs)
        c.prepare()
        if (play) c.play()
    }

    /** Laufender Titel bleibt (ohne Unterbrechung), drumherum kommt [list]. */
    private fun replaceAroundCurrent(list: List<Track>) {
        val c = controller ?: return
        val current = _play.value.track
        val k = current?.let { cur -> list.indexOfFirst { it.id == cur.id } } ?: -1
        if (c.mediaItemCount == 0 || k < 0) {
            setQueue(list, 0, 0, c.playWhenReady)
            return
        }
        val cur = c.currentMediaItemIndex
        val count = c.mediaItemCount
        if (cur + 1 < count) c.removeMediaItems(cur + 1, count)
        if (cur > 0) c.removeMediaItems(0, cur)
        val after = list.subList(k + 1, list.size)
        val before = list.subList(0, k)
        if (after.isNotEmpty()) c.addMediaItems(after.map { Graph.requestItem(it) })
        if (before.isNotEmpty()) c.addMediaItems(0, before.map { Graph.requestItem(it) })
    }

    /** keepOrder: laufender Titel an seiner Stelle; sonst an den Anfang gestellt */
    private fun withCurrentFirst(list: List<Track>, keepOrder: Boolean): List<Track> {
        val current = _play.value.track ?: return list
        val idx = list.indexOfFirst { it.id == current.id }
        return when {
            idx < 0 -> listOf(current) + list
            keepOrder -> list
            else -> listOf(current) + list.filterIndexed { i, _ -> i != idx }
        }
    }

    /** Tipp auf einen Titel in der Liste: ab hier durch diese Liste spielen. */
    fun playFrom(list: List<Track>, index: Int) {
        if (remote.isActive) {
            val (ids, start) = playWindow(list.map { it.id }, index)
            remote.play(ids, start, list.getOrNull(index))
            return
        }
        val c = controller ?: return
        val newSource = when (val v = _view.value) {
            ListView.Library -> if (library.isOffline) QueueSource.Downloads else QueueSource.Library
            is ListView.Search -> QueueSource.Search(v.query)
            is ListView.Album -> QueueSource.Album(v.name)
            ListView.Downloads -> QueueSource.Downloads
        }
        val track = list.getOrNull(index) ?: return
        if (track.id == _play.value.track?.id && newSource == Graph.source.value) {
            c.play()
            return
        }
        // Gleiche Liste wie die Warteschlange: nur springen
        if (newSource == Graph.source.value && c.mediaItemCount == list.size &&
            c.getMediaItemAt(index).mediaId == track.id
        ) {
            c.seekTo(index, 0)
            c.play()
            return
        }
        Graph.source.value = newSource
        setQueue(list, index, 0, true)
    }

    fun togglePlay() {
        if (remote.isActive) {
            if (play.value.track != null) {
                remote.playPause()
            } else {
                // Dort läuft nichts: wie hier mit der Bibliothek anfangen
                val tracks = Graph.order.value.ifEmpty { library.tracks.value }.take(MAX_PLAY_IDS)
                remote.play(tracks.map { it.id }, 0, tracks.firstOrNull())
            }
            return
        }
        val c = controller ?: return
        if (c.mediaItemCount == 0) {
            setQueue(Graph.order.value.ifEmpty { Graph.newOrder() }, 0, 0, true)
            return
        }
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        if (c.playWhenReady) c.pause() else c.play()
    }

    fun next() {
        if (remote.isActive) remote.next() else controller?.seekToNext()
    }

    fun previous() {
        if (remote.isActive) remote.previous() else controller?.seekToPrevious()
    }

    /** Wischgeste: immer das Lied davor, nicht erst zurück an den Anfang wie der Knopf. */
    fun previousTrack() {
        if (remote.isActive) {
            remote.previous() // was "zurück" heißt, entscheidet das andere Gerät
            return
        }
        val c = controller ?: return
        if (c.hasPreviousMediaItem()) c.seekToPreviousMediaItem() else c.seekTo(0)
    }

    fun seekTo(ms: Long) {
        if (remote.isActive) {
            remote.seek(ms)
            return
        }
        controller?.seekTo(ms)
        _play.value = _play.value.copy(positionMs = ms)
    }

    /** Ganze Bibliothek neu mischen, der laufende Titel spielt weiter und kommt zuerst. */
    fun reshuffle() {
        if (remote.isActive) {
            // Frisch gemischt auf das andere Gerät; die Reihenfolge hier bleibt
            val tracks = shuffled(library.tracks.value).take(MAX_PLAY_IDS)
            remote.play(tracks.map { it.id }, 0, tracks.firstOrNull())
            return
        }
        val fresh = Graph.newOrder(forceShuffle = true)
        val list = withCurrentFirst(fresh, keepOrder = false)
        Graph.order.value = list
        Graph.source.value = QueueSource.Library
        _view.value = ListView.Library
        replaceAroundCurrent(list)
        _scrollToCurrent.value++
    }

    // --- Ansichten -------------------------------------------------------

    fun openSearch() {
        _view.value = ListView.Search("")
    }

    fun setQuery(q: String) {
        _view.value = ListView.Search(q)
    }

    fun showAlbum(track: Track) {
        val all = if (library.isOffline) downloaded.value.values.toList() else tracks.value
        _view.value = ListView.Album(track.album, albumTracks(all, track))
        _screen.value = Screen.MAIN
    }

    fun showDownloads() {
        _view.value = ListView.Downloads
    }

    /** Zurück zur ganzen Bibliothek: weiter mit dem laufenden Titel (wie Esc am Desktop). */
    fun showLibrary() {
        _view.value = ListView.Library
        val src = Graph.source.value
        if (src != QueueSource.Library && !library.isOffline && controller?.mediaItemCount != 0 && !remote.isActive) {
            Graph.source.value = QueueSource.Library
            replaceAroundCurrent(withCurrentFirst(Graph.order.value.ifEmpty { Graph.newOrder() }, keepOrder = true))
        }
        _scrollToCurrent.value++
    }

    fun downloadedList(): List<Track> = sortedTracks(downloaded.value.values.toList())

    fun open(screen: Screen) {
        _screen.value = screen
    }

    // --- Andere Geräte ----------------------------------------------------

    fun openDevices() {
        remote.setListOpen(true)
        _devicesOpen.value = true
    }

    fun closeDevices() {
        remote.setListOpen(false)
        _devicesOpen.value = false
    }

    /** Ab jetzt steuern Knöpfe und Liste das andere Gerät; hier läuft weiter, was läuft. */
    fun controlRemote(session: RemoteSession) {
        remote.select(session)
        closeDevices()
    }

    fun controlLocal() {
        remote.selectLocal()
        closeDevices()
    }

    /** Warteschlange und Position von hier auf [session] übertragen, hier anhalten. */
    fun transferTo(session: RemoteSession) {
        val c = controller
        val ids = c?.let { (0 until it.mediaItemCount).map { i -> it.getMediaItemAt(i).mediaId } }.orEmpty()
        remote.select(session)
        closeDevices()
        if (c == null || ids.isEmpty()) return
        val (window, start) = playWindow(ids, c.currentMediaItemIndex)
        remote.play(window, start, _play.value.track, startPositionMs = c.currentPosition.takeIf { it > 0 })
        c.pause()
    }

    fun setRemoteVolume(percent: Int) = remote.setVolume(percent)

    fun toggleRemoteMute() = remote.toggleMute()

    /** Lautstärketasten beim Steuern eines anderen Geräts; false = normal behandeln */
    fun remoteVolumeKey(up: Boolean): Boolean {
        if (!remoteTakesVolumeKeys()) return false
        remote.volumeStep(up)
        return true
    }

    fun remoteTakesVolumeKeys(): Boolean {
        val s = remote.target.value?.session ?: return false
        return s.canStepVolume || (s.canSetVolume && s.volume != null)
    }

    /** Abfragen nur, solange die App zu sehen ist */
    fun setVisible(visible: Boolean) = remote.setVisible(visible)

    private fun RemoteView.toPlayState(now: Long): PlayState {
        // Bekannte Titel aus der Bibliothek: dort sind falsche Ordner-Cover schon aussortiert
        val track = session.track?.let { library.find(it.id) ?: it }
        return PlayState(
            track = track,
            isPlaying = track != null && !session.paused,
            playWhenReady = track != null && !session.paused,
            positionMs = positionMs(now),
            durationMs = track?.durationMs ?: 0,
            remote = session,
        )
    }

    private fun toast(text: String) {
        Toast.makeText(getApplication(), text, Toast.LENGTH_LONG).show()
    }

    // --- Downloads -------------------------------------------------------

    /** Ab [CONFIRM_FROM] Titeln erst Größe und freien Platz zeigen. */
    fun download(tracks: List<Track>) {
        val pending = downloadQueue.value.pending
        val missing = tracks.filter { it.id !in pending && !Graph.downloads.isDownloaded(it.id) }
        when {
            missing.isEmpty() -> toast(getApplication<Application>().getString(R.string.download_nothing_left))
            missing.size < CONFIRM_FROM -> Downloader.enqueue(getApplication(), missing)
            else -> askDownload(missing)
        }
    }

    fun downloadLibrary() = download(sortedTracks(tracks.value))

    private fun askDownload(tracks: List<Track>) {
        val request = DownloadRequest(tracks, freeBytes = Graph.downloads.freeBytes())
        _downloadRequest.value = request
        sizeJob?.cancel()
        sizeJob = viewModelScope.launch {
            val bytes = try {
                withContext(Dispatchers.IO) { Graph.api.totalSize(tracks.map { it.id }) { ensureActive() } }
            } catch (_: IOException) {
                null
            }
            _downloadRequest.value = request.copy(bytes = bytes, sizeFailed = bytes == null)
        }
    }

    fun confirmDownload() {
        _downloadRequest.value?.let { Downloader.enqueue(getApplication(), it.tracks) }
        dismissDownload()
    }

    fun dismissDownload() {
        sizeJob?.cancel()
        _downloadRequest.value = null
    }

    fun retryFailed() = Downloader.enqueue(getApplication(), downloadQueue.value.failed)

    fun downloadAlbum(track: Track) = download(albumTracks(tracks.value, track))

    fun cancelDownloads() = Downloader.cancelAll(getApplication())

    fun clearFailed() = Graph.downloadQueue.clearFailed()

    fun setWifiOnly(on: Boolean) {
        Graph.settings.update { it.copy(downloadOnWifiOnly = on) }
        Downloader.restart(getApplication())
    }

    fun deleteDownload(track: Track) {
        Graph.downloads.delete(track)
        library.refreshOfflineList()
    }

    fun deleteAllDownloads() {
        cancelDownloads()
        Graph.downloads.deleteAll()
        library.refreshOfflineList()
    }

    fun dismissError() {
        Graph.playbackError.value = null
    }

    // --- Konto -----------------------------------------------------------

    fun logout() {
        remote.selectLocal()
        cancelDownloads()
        val c = controller
        c?.stop()
        c?.clearMediaItems()
        Graph.order.value = emptyList()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { Graph.api.logout() }
            Graph.settings.saveLogin(null)
            library.clear()
            _screen.value = Screen.MAIN
            _view.value = ListView.Library
        }
    }

    /** Nach erfolgreicher Einrichtung */
    fun loggedIn() {
        Graph.order.value = emptyList()
        controller?.clearMediaItems()
        startLibrary()
    }

    override fun onCleared() {
        controller?.release()
        controller = null
    }

    private companion object {
        const val CONFIRM_FROM = 100
    }
}
