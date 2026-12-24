package io.github.epiklal.jfclite.download

import io.github.epiklal.jfclite.data.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/**
 * Was noch heruntergeladen werden soll. Liegt als eine Datei neben den Downloads, damit auch
 * die ganze Bibliothek (Tausende Titel) hineinpasst und einen Neustart übersteht. Geschrieben
 * wird nur beim Ändern der Liste und am Ende eines Laufs: Fertiges erkennt [isDownloaded].
 */
class DownloadQueue(private val file: File, private val isDownloaded: (String) -> Boolean) {
    data class State(
        val pending: Map<String, Track> = emptyMap(),
        val failed: List<Track> = emptyList(),
        val done: Int = 0,
        /** Zählt Fehlversuche: Maps sind ohne Blick auf die Reihenfolge gleich, der StateFlow verwürfe sonst das Umsortieren */
        val retries: Int = 0,
    ) {
        val total: Int get() = done + failed.size + pending.size
    }

    @Serializable
    private data class Saved(val pending: List<Track>, val failed: List<Track> = emptyList(), val done: Int = 0)

    private val json = Json { ignoreUnknownKeys = true }
    private val active = HashSet<String>()
    private val attempts = HashMap<String, Int>()

    private val _state = MutableStateFlow(load())
    val state: StateFlow<State> = _state.asStateFlow()

    private fun load(): State {
        val saved = try {
            json.decodeFromString<Saved>(file.readText())
        } catch (_: Exception) {
            return State()
        }
        val (finished, open) = saved.pending.partition { isDownloaded(it.id) }
        return State(open.associateBy { it.id }, saved.failed, if (open.isEmpty()) 0 else saved.done + finished.size)
    }

    @Synchronized
    fun save() {
        val s = _state.value
        try {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(json.encodeToString(Saved(s.pending.values.toList(), s.failed, s.done)))
            tmp.renameTo(file)
        } catch (_: IOException) {
            // Speicher voll: die Liste gilt dann nur, bis die App beendet wird
        }
    }

    /** Hängt an, was noch fehlt; gibt zurück, wie viele Titel dazugekommen sind. */
    @Synchronized
    fun add(tracks: List<Track>): Int {
        val old = _state.value
        val new = tracks.filter { it.id !in old.pending && !isDownloaded(it.id) }.associateBy { it.id }
        if (new.isEmpty()) return 0
        new.keys.forEach(attempts::remove)
        _state.value = State(
            pending = old.pending + new,
            failed = old.failed.filter { it.id !in new },
            done = if (old.pending.isEmpty()) 0 else old.done,
        )
        save()
        return new.size
    }

    /** Nächster Titel, den noch keiner lädt; er bleibt bis [done] oder [fail] in der Liste. */
    @Synchronized
    fun next(): Track? = _state.value.pending.values.firstOrNull { it.id !in active }?.also { active += it.id }

    /** Falsch, sobald abgebrochen wurde: dann soll der Titel nicht mehr fertig werden. */
    operator fun contains(id: String) = id in _state.value.pending

    /** Titel wieder freigeben, ohne dass er als Versuch zählt */
    @Synchronized
    fun release(id: String) {
        active -= id
    }

    @Synchronized
    fun done(id: String) {
        active -= id
        attempts -= id
        val s = _state.value
        if (id in s.pending) _state.value = s.copy(pending = s.pending - id, done = s.done + 1)
    }

    /** Fehlversuch: der Titel kommt ans Ende, nach [MAX_ATTEMPTS] (oder mit [forGood]) gilt er als fehlgeschlagen. */
    @Synchronized
    fun fail(id: String, forGood: Boolean = false) {
        active -= id
        val s = _state.value
        val track = s.pending[id] ?: return
        val n = (attempts[id] ?: 0) + 1
        attempts[id] = n
        _state.value = if (forGood || n >= MAX_ATTEMPTS) {
            attempts -= id
            s.copy(pending = s.pending - id, failed = s.failed + track)
        } else {
            s.copy(pending = s.pending - id + (id to track), retries = s.retries + 1)
        }
    }

    /** Nach neuem Einlesen auf dem Server: Titel, die es nicht mehr gibt, würden nur 404 liefern. */
    @Synchronized
    fun retain(library: List<Track>) {
        val s = _state.value
        if (s.pending.isEmpty()) return
        val ids = library.mapTo(HashSet()) { it.id }
        val rest = s.pending.filterKeys { it in ids }
        if (rest.size == s.pending.size) return
        _state.value = s.copy(pending = rest)
        save()
    }

    @Synchronized
    fun clear() {
        attempts.clear()
        _state.value = State()
        save()
    }

    @Synchronized
    fun clearFailed() {
        _state.value = _state.value.copy(failed = emptyList())
        save()
    }

    companion object {
        const val MAX_ATTEMPTS = 3
    }
}
