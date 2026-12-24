package io.github.epiklal.jfclite

import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.work.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import io.github.epiklal.jfclite.data.JellyfinApi
import io.github.epiklal.jfclite.data.Library
import io.github.epiklal.jfclite.data.LibraryStatus
import io.github.epiklal.jfclite.data.Settings
import io.github.epiklal.jfclite.data.StartMode
import io.github.epiklal.jfclite.data.ThemeMode
import io.github.epiklal.jfclite.data.Track
import io.github.epiklal.jfclite.data.shuffled
import io.github.epiklal.jfclite.data.sortedTracks
import io.github.epiklal.jfclite.download.DownloadQueue
import io.github.epiklal.jfclite.download.DownloadStore
import io.github.epiklal.jfclite.download.Downloader
import io.github.epiklal.jfclite.playback.SystemVolume
import io.github.epiklal.jfclite.remote.RemoteController
import io.github.epiklal.jfclite.remote.RemoteReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.Executors

class JfcApp : Application(), Configuration.Provider, ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        Graph.init(this)
        watchNetwork()
        followThemeSetting()
        Graph.receiver.start()
        resumeDownloads()
    }

    /** Server wieder erreichbar oder Bibliothek neu geladen: offene Downloads gleich weiterführen. */
    private fun resumeDownloads() {
        Graph.scope.launch {
            Graph.library.status.collect { status ->
                if (status != LibraryStatus.Ready) return@collect
                Graph.downloadQueue.retain(Graph.library.tracks.value)
                Downloader.resume(this@JfcApp)
            }
        }
    }

    /**
     * Ab Android 12 auch dem System sagen, ob die App hell oder dunkel ist: dann passen
     * Startfenster und Systemdialoge dazu. Die Activity zeichnet sich dabei nur neu
     * (configChanges im Manifest), sie wird nicht neu erzeugt.
     */
    private fun followThemeSetting() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val ui = getSystemService(UiModeManager::class.java) ?: return
        Graph.scope.launch {
            Graph.settings.prefs.map { it.themeMode }.distinctUntilChanged().collect { mode ->
                ui.setApplicationNightMode(
                    when (mode) {
                        ThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
                        ThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
                        ThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
                    },
                )
            }
        }
    }

    /** Netz wieder da und gerade offline: Server erneut prüfen, dann geht es mit der ganzen Bibliothek weiter. */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Graph.receiver.networkAvailable(network)
                if (!Graph.library.isOffline) return
                Graph.scope.launch {
                    delay(2_000) // die neue Verbindung braucht oft einen Moment, bis sie wirklich trägt
                    if (Graph.library.isOffline) Graph.library.start()
                }
            }
        })
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setExecutor(Executors.newFixedThreadPool(2)).build()

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient(Graph.http)
        .crossfade(true)
        .build()
}

/** Wo gerade abgespielt wird: ganze Bibliothek, ein Album, Suchergebnisse, Downloads */
sealed interface QueueSource {
    data object Library : QueueSource
    data class Album(val name: String) : QueueSource
    data class Search(val query: String) : QueueSource
    data object Downloads : QueueSource
    /** Von einem anderen Gerät aus gestartet */
    data object Remote : QueueSource
}

/** Alles, was App und Wiedergabe-Dienst gemeinsam brauchen (beide laufen im selben Prozess). */
object Graph {
    lateinit var app: Context
        private set
    lateinit var settings: Settings
        private set
    lateinit var api: JellyfinApi
        private set
    lateinit var downloads: DownloadStore
        private set
    lateinit var downloadQueue: DownloadQueue
        private set
    lateinit var library: Library
        private set
    lateinit var volume: SystemVolume
        private set
    /** Hält die Verbindung, über die andere Geräte dieses Handy steuern */
    lateinit var receiver: RemoteReceiver
        private set
    /** Steuert ein anderes Gerät; hier statt im ViewModel, damit die Wahl das Schließen der App übersteht */
    lateinit var remote: RemoteController
        private set

    /** Hängt den Token als Header an alles, was an den eigenen Server geht (Streams, Cover). */
    lateinit var http: OkHttpClient
        private set

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Reihenfolge der ganzen Bibliothek (gemischt oder sortiert) */
    val order = MutableStateFlow<List<Track>>(emptyList())
    val source = MutableStateFlow<QueueSource>(QueueSource.Library)

    /** Meldung, wenn die Wiedergabe nach mehreren Fehlern aufgegeben hat */
    val playbackError = MutableStateFlow<String?>(null)

    fun init(context: Context) {
        app = context.applicationContext
        settings = Settings(app)
        val base = OkHttpClient.Builder().build()
        api = JellyfinApi(base, settings.deviceId, deviceName(app))
        http = base.newBuilder().addInterceptor { chain ->
            val req = chain.request()
            val server = api.serverUrl.toHttpUrlOrNull()
            if (server != null && req.header("Authorization") == null &&
                req.url.host == server.host && req.url.port == server.port
            ) {
                chain.proceed(req.newBuilder().header("Authorization", api.authHeader()).build())
            } else {
                chain.proceed(req)
            }
        }.build()
        downloads = DownloadStore(app)
        downloadQueue = DownloadQueue(downloads.queueFile, downloads::isDownloaded)
        library = Library(app, api, settings, downloads)
        volume = SystemVolume(app)
        receiver = RemoteReceiver(app, scope)
        remote = RemoteController(api, scope)
    }

    /**
     * Gerätename aus den Android-Einstellungen ("Über das Telefon"), den man selbst ändern kann,
     * sonst das Modell. So lassen sich zwei gleiche Handys in Geräte-Listen auseinanderhalten.
     */
    private fun deviceName(context: Context): String {
        val custom = try {
            android.provider.Settings.Global.getString(context.contentResolver, android.provider.Settings.Global.DEVICE_NAME)
        } catch (_: Exception) {
            null
        }
        return custom?.trim()?.takeIf { it.isNotEmpty() } ?: Build.MODEL ?: "Android"
    }

    /** Neue Reihenfolge der ganzen Bibliothek nach Einstellung (oder immer gemischt). */
    fun newOrder(forceShuffle: Boolean = false): List<Track> {
        val all = library.tracks.value
        val list = if (forceShuffle || settings.prefs.value.startMode == StartMode.SHUFFLE) shuffled(all) else sortedTracks(all)
        order.value = list
        return list
    }

    /** Das, was der Dienst abspielt: heruntergeladene Datei, sonst direkter Stream. */
    fun mediaItem(track: Track): MediaItem {
        val uri = if (downloads.isDownloaded(track.id)) {
            Uri.fromFile(downloads.audioFile(track.id))
        } else {
            Uri.parse(api.streamUrl(track.id))
        }
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(uri)
            .setMediaMetadata(metadata(track))
            .build()
    }

    /** Nur ID + Anzeige, so schickt die Oberfläche Titel an den Dienst. */
    fun requestItem(track: Track): MediaItem =
        MediaItem.Builder().setMediaId(track.id).setMediaMetadata(metadata(track)).build()

    private fun metadata(track: Track) = MediaMetadata.Builder()
        .setTitle(track.title)
        .setArtist(track.artist)
        .setAlbumTitle(track.album)
        .setArtworkUri(coverUri(track, 512))
        .setIsPlayable(true)
        .setIsBrowsable(false)
        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        .build()

    /** Cover: offline gespeichert, sonst vom Server; null wenn es keins gibt. */
    fun coverUri(track: Track, size: Int): Uri? {
        if (track.coverId.isEmpty()) return null
        val file = downloads.coverFile(track.coverId)
        if (file.exists()) return Uri.fromFile(file)
        if (library.isOffline || api.serverUrl.isEmpty()) return null
        return Uri.parse(api.coverUrl(track.coverId, size))
    }

    /** Für Coil: String-URL oder Datei */
    fun coverModel(track: Track, size: Int): Any? = coverUri(track, size)?.let {
        if (it.scheme == "file") java.io.File(it.path!!) else it.toString()
    }
}
