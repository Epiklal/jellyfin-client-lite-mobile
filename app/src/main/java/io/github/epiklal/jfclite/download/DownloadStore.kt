package io.github.epiklal.jfclite.download

import android.content.Context
import io.github.epiklal.jfclite.data.LyricLine
import io.github.epiklal.jfclite.data.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
private data class StoredLyric(val s: Long? = null, val t: String)

/**
 * Heruntergeladene Titel im privaten Speicher der App: die Audiodatei
 * unverändert wie vom Server (kein Transcoding), dazu Cover und Songtext,
 * damit offline alles da ist. Ein Titel zählt erst als heruntergeladen,
 * wenn seine Datei fertig ist (erst .part, dann umbenannt).
 */
class DownloadStore(context: Context) {
    private val root = File(context.filesDir, "downloads")
    private val audioDir = File(root, "audio").apply { mkdirs() }
    private val coverDir = File(root, "covers").apply { mkdirs() }
    private val lyricsDir = File(root, "lyrics").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true }

    private val indexFile = File(root, "index.json")
    private var indexWrittenAt = 0L
    private var indexDirty = false

    val queueFile = File(root, "queue.json")

    private val _tracks = MutableStateFlow(readIndex())
    /**
     * Alle fertig heruntergeladenen Titel mit ihren Angaben: die bleiben auch
     * dann erhalten, wenn der Server weg ist oder die Bibliothek neu lädt.
     */
    val tracks: StateFlow<Map<String, Track>> = _tracks.asStateFlow()

    private fun readIndex(): Map<String, Track> {
        val list = try {
            json.decodeFromString<List<Track>>(indexFile.readText())
        } catch (_: Exception) {
            emptyList()
        }
        // nur, was auch wirklich als Datei da ist
        return list.filter { audioFile(it.id).exists() }.associateBy { it.id }
    }

    @Synchronized
    private fun writeIndex(map: Map<String, Track>) {
        _tracks.value = map
        indexWrittenAt = System.currentTimeMillis()
        indexDirty = false
        val tmp = File(root, "index.json.tmp")
        tmp.writeText(json.encodeToString(map.values.toList()))
        tmp.renameTo(indexFile)
    }

    fun isDownloaded(id: String) = id in _tracks.value

    fun audioFile(id: String) = File(audioDir, id)
    fun partFile(id: String) = File(audioDir, "$id.part")
    fun coverFile(coverId: String) = File(coverDir, "$coverId.jpg")
    private fun lyricsFile(id: String) = File(lyricsDir, "$id.json")

    @Synchronized
    fun finish(track: Track) {
        partFile(track.id).renameTo(audioFile(track.id))
        val map = _tracks.value + (track.id to track)
        // Bei Tausenden Titeln nicht nach jedem die ganze Datei neu schreiben
        if (System.currentTimeMillis() - indexWrittenAt in 0 until INDEX_INTERVAL_MS) {
            _tracks.value = map
            indexDirty = true
        } else {
            writeIndex(map)
        }
    }

    /** Am Ende eines Laufs: aufgeschobenes Schreiben nachholen */
    @Synchronized
    fun flush() {
        if (indexDirty) writeIndex(_tracks.value)
    }

    fun freeBytes(): Long = root.usableSpace

    /** Neue Angaben vom Server übernehmen (z.B. korrigierte Tags). */
    @Synchronized
    fun refreshMetadata(library: List<Track>) {
        val current = _tracks.value
        if (current.isEmpty()) return
        val fresh = library.filter { it.id in current }.associateBy { it.id }
        val merged = current.mapValues { (id, old) -> fresh[id] ?: old }
        if (merged != current) writeIndex(merged)
    }

    fun saveLyrics(id: String, lines: List<LyricLine>) {
        lyricsFile(id).writeText(json.encodeToString(lines.map { StoredLyric(it.startMs, it.text) }))
    }

    /** null = nicht gespeichert (dann beim Server fragen) */
    fun loadLyrics(id: String): List<LyricLine>? {
        val f = lyricsFile(id)
        if (!f.exists()) return null
        return try {
            json.decodeFromString<List<StoredLyric>>(f.readText()).map { LyricLine(it.s, it.t) }
        } catch (_: Exception) {
            null
        }
    }

    /** Cover nur löschen, wenn kein anderer heruntergeladener Titel es noch braucht. */
    @Synchronized
    fun delete(track: Track) {
        audioFile(track.id).delete()
        partFile(track.id).delete()
        lyricsFile(track.id).delete()
        val rest = _tracks.value - track.id
        writeIndex(rest)
        if (track.coverId.isNotEmpty() && rest.values.none { it.coverId == track.coverId }) {
            coverFile(track.coverId).delete()
        }
    }

    @Synchronized
    fun deleteAll() {
        for (dir in listOf(audioDir, coverDir, lyricsDir)) dir.listFiles()?.forEach { it.delete() }
        writeIndex(emptyMap())
    }

    fun bytesUsed(): Long = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private companion object {
        const val INDEX_INTERVAL_MS = 5_000L
    }
}
