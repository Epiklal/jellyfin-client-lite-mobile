package io.github.epiklal.jfclite.data

import android.content.Context
import io.github.epiklal.jfclite.download.DownloadStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

sealed interface LibraryStatus {
    data object Idle : LibraryStatus
    data class Loading(val loaded: Int, val total: Int) : LibraryStatus
    data object Ready : LibraryStatus
    /** Server nicht erreichbar: nur Heruntergeladenes spielbar */
    data class Offline(val reason: String) : LibraryStatus
    data object LoggedOut : LibraryStatus
}

@Serializable
private data class Cache(
    val version: Int,
    val serverUrl: String,
    val userId: String,
    val fetchedAt: String,
    val tracks: List<Track>,
)

/**
 * Die Titel-Liste: beim Start sofort aus dem Cache, dann wird mit drei
 * billigen Zähl-Abfragen geprüft, ob sich auf dem Server etwas geändert hat
 * (wie im Desktop-Player) - neu geladen wird nur dann.
 */
class Library(
    context: Context,
    private val api: JellyfinApi,
    private val settings: Settings,
    private val downloads: DownloadStore,
) {
    private val cacheFile = File(context.filesDir, "library.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    private val _tracks = MutableStateFlow<List<Track>>(emptyList())
    /** Alle Titel, die gerade spielbar sind (offline: nur Heruntergeladenes) */
    val tracks: StateFlow<List<Track>> = _tracks.asStateFlow()

    private val _status = MutableStateFlow<LibraryStatus>(LibraryStatus.Idle)
    val status: StateFlow<LibraryStatus> = _status.asStateFlow()

    @Volatile private var byId: Map<String, Track> = emptyMap()

    /** Titel, die ein anderes Gerät hier abspielen ließ, die aber (noch) nicht in der Liste sind */
    private val extra = java.util.concurrent.ConcurrentHashMap<String, Track>()

    fun find(id: String): Track? = byId[id] ?: downloads.tracks.value[id] ?: extra[id]

    fun addExtra(tracks: List<Track>) {
        for (t in tracks) if (byId[t.id] == null) extra[t.id] = t
    }

    val isOffline get() = _status.value is LibraryStatus.Offline

    private fun publish(list: List<Track>) {
        byId = list.associateBy { it.id }
        _tracks.value = list
    }

    /** Beim App-Start und bei "Erneut versuchen". */
    suspend fun start() = mutex.withLock {
        withContext(Dispatchers.IO) {
            val login = settings.login.value
            if (login == null) {
                _status.value = LibraryStatus.LoggedOut
                return@withContext
            }
            api.use(login)

            val cached = loadCache(login)
            if (cached != null && _tracks.value.isEmpty()) publish(cached.tracks)

            try {
                api.checkToken()
                if (cached == null || changed(cached)) fetch(login) else {
                    if (_tracks.value !== cached.tracks) publish(cached.tracks)
                    _status.value = LibraryStatus.Ready
                }
                downloads.refreshMetadata(_tracks.value)
            } catch (e: ApiError) {
                failed(e)
            } catch (e: IOException) {
                goOffline(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun failed(e: ApiError) {
        if (e.kind == ApiError.Kind.TOKEN_EXPIRED) {
            settings.saveLogin(null)
            publish(emptyList())
            _status.value = LibraryStatus.LoggedOut
        } else goOffline(e.message ?: "")
    }

    private fun goOffline(reason: String) {
        publish(sortedTracks(downloads.tracks.value.values.toList()))
        _status.value = LibraryStatus.Offline(reason)
    }

    /** Titel wurde lokal gelöscht und wir sind offline: aus der Liste nehmen. */
    fun refreshOfflineList() {
        if (isOffline) publish(sortedTracks(downloads.tracks.value.values.toList()))
    }

    /** Ganze Bibliothek neu laden, z.B. wenn Streams 404 liefern (Server hat neu eingelesen). */
    suspend fun reload() = mutex.withLock {
        withContext(Dispatchers.IO) {
            val login = settings.login.value ?: return@withContext
            try {
                api.checkToken()
                fetch(login)
                downloads.refreshMetadata(_tracks.value)
            } catch (e: ApiError) {
                failed(e)
            } catch (e: IOException) {
                goOffline(e.message ?: "")
            }
        }
    }

    private fun fetch(login: Login) {
        // 10 min Puffer gegen leicht verstellte Uhren zwischen Handy und Server
        val fetchedAt = isoFormat().format(Date(System.currentTimeMillis() - 600_000))
        _status.value = LibraryStatus.Loading(0, 0)
        val list = api.fetchAllTracks { loaded, total -> _status.value = LibraryStatus.Loading(loaded, total) }
        publish(list)
        _status.value = LibraryStatus.Ready
        saveCache(Cache(CACHE_VERSION, login.serverUrl, login.userId, fetchedAt, list))
    }

    /**
     * Andere Anzahl = gelöscht/hinzugefügt, neueres Speicherdatum = geändert,
     * gecachte IDs fehlen = Bibliothek neu eingelesen (z.B. nach Server-Umzug,
     * dann liefert jeder Titel aus dem Cache 404).
     */
    private fun changed(cache: Cache): Boolean {
        if (api.countTracks() != cache.tracks.size) return true
        if (api.countTracks("MinDateLastSaved" to cache.fetchedAt) > 0) return true
        val sample = cache.tracks.shuffled().take(ID_SAMPLE_SIZE)
        return sample.isNotEmpty() && api.countTracks("Ids" to sample.joinToString(",") { it.id }) < sample.size
    }

    private fun loadCache(login: Login): Cache? = try {
        json.decodeFromString<Cache>(cacheFile.readText()).takeIf {
            it.version == CACHE_VERSION && it.serverUrl == login.serverUrl && it.userId == login.userId
        }
    } catch (_: Exception) {
        null
    }

    private fun saveCache(cache: Cache) {
        try {
            val tmp = File(cacheFile.path + ".tmp")
            tmp.writeText(json.encodeToString(cache))
            tmp.renameTo(cacheFile)
        } catch (_: IOException) {
            // ohne Cache geht es auch, dann eben beim nächsten Start langsamer
        }
    }

    fun clear() {
        cacheFile.delete()
        publish(emptyList())
        _status.value = LibraryStatus.LoggedOut
    }

    private fun isoFormat() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    companion object {
        const val CACHE_VERSION = 1
        const val ID_SAMPLE_SIZE = 5
    }
}
