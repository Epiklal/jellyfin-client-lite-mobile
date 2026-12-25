package io.github.epiklal.jfclite.playback

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import io.github.epiklal.jfclite.Graph
import io.github.epiklal.jfclite.QueueSource
import io.github.epiklal.jfclite.R
import io.github.epiklal.jfclite.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors

/**
 * Spielt im Hintergrund weiter, auch bei ausgeschaltetem Bildschirm: Media3
 * zeigt dafür die Benachrichtigung mit Steuerung, Sperrbildschirm,
 * Kopfhörer- und Bluetooth-Tasten funktionieren darüber.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private lateinit var player: ExoPlayer
    private lateinit var reporter: Reporter
    private var errorsInRow = 0
    private var lastReloadAt = -RELOAD_COOLDOWN_MS

    override fun onCreate() {
        super.onCreate()
        val http = OkHttpDataSource.Factory(Graph.http)
        val dataSource = DefaultDataSource.Factory(this, http)
        // Download gelöscht, während der Titel in der Warteschlange steht: dann vom Server
        val audio = ResolvingDataSource.Factory(dataSource) { spec ->
            val file = spec.uri.takeIf { it.scheme == "file" }?.path?.let(::File)
            if (file == null || file.exists()) spec else spec.withUri(Uri.parse(Graph.api.streamUrl(file.name)))
        }
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(audio))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true) // Kopfhörer raus = Pause
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.addListener(listener)

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val bitmaps = CacheBitmapLoader(
            DataSourceBitmapLoader(MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor()), dataSource),
        )
        session = MediaSession.Builder(this, player)
            .setCallback(callback)
            .setSessionActivity(open)
            .setBitmapLoader(bitmaps)
            .build()
        reporter = Reporter(player, Graph.scope).also { it.start() }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    /** App aus der Übersicht gewischt: weiterspielen, wenn Musik läuft, sonst beenden. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        reporter.stop()
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    private val callback = object : MediaSession.Callback {
        /** Titel kommen von der Oberfläche nur mit ID: Adresse (Datei oder Stream) setzt der Dienst. */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val resolved = mediaItems.mapNotNull { item ->
                Graph.library.find(item.mediaId)?.let { Graph.mediaItem(it) }
            }.toMutableList()
            return Futures.immediateFuture(resolved)
        }

        /** Wiedergabe fortsetzen aus den Android-Medien-Steuerelementen nach Neustart. */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            return Graph.scope.future {
                if (Graph.library.tracks.value.isEmpty()) Graph.library.start()
                val tracks = Graph.order.value.ifEmpty { Graph.newOrder() }
                MediaSession.MediaItemsWithStartPosition(tracks.map { Graph.mediaItem(it) }, 0, 0)
            }
        }
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                errorsInRow = 0
                Graph.playbackError.value = null
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            // Am Ende der Liste: ganze Bibliothek neu mischen und weiter
            if (state == Player.STATE_ENDED) restartWithFreshShuffle()
        }

        override fun onPlayerError(error: PlaybackException) {
            val http = error.cause as? HttpDataSource.InvalidResponseCodeException
            val now = SystemClock.elapsedRealtime()
            if (http?.responseCode == 404 && !Graph.library.isOffline && now - lastReloadAt > RELOAD_COOLDOWN_MS) {
                // Vielleicht hat der Server die Bibliothek neu eingelesen und die IDs aus dem Cache
                // gibt es nicht mehr. Höchstens einmal pro Minute nachsehen: liefert der Server
                // gar keine Dateien (Musik-Laufwerk weg), wäre das sonst eine Endlosschleife
                // aus Bibliothek laden, mischen, 404.
                lastReloadAt = now
                val failedId = player.currentMediaItem?.mediaId
                Graph.scope.launch {
                    Graph.library.reload()
                    if (failedId != null && Graph.library.find(failedId) != null) {
                        // ID gibt es noch, nur die Datei nicht: wie jeder andere Fehler zählen
                        skipAfterError(error)
                    } else {
                        restartWithFreshShuffle()
                    }
                }
                return
            }
            val network = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
            if (network && !Graph.library.isOffline) {
                // Netz weg? Server prüfen; ist er nicht erreichbar, mit den Downloads weiterspielen
                // (klappt auch, wenn die App gerade nicht offen ist).
                Graph.scope.launch(Dispatchers.Main) {
                    Graph.library.start()
                    if (Graph.library.isOffline) switchToDownloads() else skipAfterError(error)
                }
                return
            }
            skipAfterError(error)
        }
    }

    // Hier und unten kein play(): der Player merkt sich über Fehler hinweg, ob er spielen oder pausiert sein soll

    private fun skipAfterError(error: PlaybackException) {
        errorsInRow++
        if (errorsInRow < MAX_ERRORS_IN_ROW && player.mediaItemCount > 1) {
            if (player.hasNextMediaItem()) player.seekToNextMediaItem() else player.seekTo(0, 0)
            player.prepare()
        } else {
            Graph.playbackError.value = getString(R.string.error_playback, error.errorCodeName)
        }
    }

    /** Die Oberfläche macht dasselbe, wenn sie offen ist; wer zuerst kommt, setzt die Quelle. */
    private fun switchToDownloads() {
        if (Graph.source.value == QueueSource.Downloads) return
        Graph.source.value = QueueSource.Downloads
        val tracks = Graph.newOrder()
        if (tracks.isEmpty()) {
            Graph.playbackError.value = getString(R.string.error_offline_no_downloads)
            return
        }
        Graph.playbackError.value = null
        errorsInRow = 0
        player.setMediaItems(tracks.map { Graph.mediaItem(it) }, 0, 0)
        player.prepare()
    }

    private fun restartWithFreshShuffle() {
        Graph.scope.launch(Dispatchers.Main) {
            val tracks = Graph.newOrder(forceShuffle = true)
            if (tracks.isEmpty()) return@launch
            Graph.source.value = QueueSource.Library
            player.setMediaItems(tracks.map { Graph.mediaItem(it) }, 0, 0)
            player.prepare()
        }
    }

    companion object {
        const val MAX_ERRORS_IN_ROW = 5
        const val RELOAD_COOLDOWN_MS = 60_000L
    }
}
