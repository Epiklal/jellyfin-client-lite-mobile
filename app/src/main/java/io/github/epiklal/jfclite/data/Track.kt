package io.github.epiklal.jfclite.data

import kotlinx.serialization.Serializable
import kotlin.random.Random

@Serializable
data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    /** Jellyfin-Ticks (1 Tick = 100 ns) */
    val durationTicks: Long,
    val albumId: String = "",
    /** Position im Album: CD * 1000 + Titelnummer */
    val trackNo: Int = 0,
    /** Eintrag mit dem passenden Bild, leer wenn es keins gibt */
    val coverId: String = "",
) {
    val durationMs: Long get() = durationTicks / 10_000

    /** Für die Suche: Titel, Interpret und Album in Kleinbuchstaben */
    @kotlinx.serialization.Transient
    val haystack: String = "$title\n$artist\n$album".lowercase()
}

fun formatDuration(ms: Long): String {
    val secs = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(secs / 60, secs % 60)
}

/** Steuer- und Bidi-Zeichen aus Tags entfernen (wie im Desktop-Player). */
private val UNSAFE_CHARS = Regex("[\\x00-\\x1f\\x7f-\\x9f\\u202a-\\u202e\\u2066-\\u2069]+")

fun cleanTag(value: String?): String = UNSAFE_CHARS.replace(value ?: "", " ").trim()

/**
 * Zufällige Reihenfolge, in der sich die Titel eines Interpreten über die
 * ganze Liste verteilen, statt wie bei reinem Zufall oft nah beieinander zu
 * landen. Gleiche Logik wie client.shuffled() im Desktop-Player.
 */
fun shuffled(tracks: List<Track>, random: Random = Random.Default): List<Track> {
    val byArtist = LinkedHashMap<String, MutableList<Track>>()
    for (track in tracks) byArtist.getOrPut(track.artist.lowercase()) { mutableListOf() }.add(track)
    val placed = ArrayList<Pair<Double, Track>>(tracks.size)
    for (group in byArtist.values) {
        group.shuffle(random)
        val start = random.nextDouble()
        group.forEachIndexed { i, track ->
            placed += ((start + i + random.nextDouble(-0.2, 0.2)) / group.size) to track
        }
    }
    placed.sortBy { it.first }
    val result = placed.mapTo(ArrayList(placed.size)) { it.second }
    // Der erste Durchlauf schiebt Wiederholungen ans Ende, der zweite
    // (rückwärts) verteilt sie von dort wieder nach vorn.
    separateArtists(result)
    result.reverse()
    separateArtists(result)
    return result
}

private fun separateArtists(tracks: MutableList<Track>) {
    for (i in 1 until tracks.size) {
        val artist = tracks[i - 1].artist.lowercase()
        if (tracks[i].artist.lowercase() != artist) continue
        val j = (i + 1 until tracks.size).firstOrNull { tracks[it].artist.lowercase() != artist }
            ?: return // ab hier nur noch dieser Interpret
        val tmp = tracks[i]
        tracks[i] = tracks[j]
        tracks[j] = tmp
    }
}

fun sortedTracks(tracks: List<Track>): List<Track> = tracks.sortedWith(
    compareBy<Track>({ it.artist.lowercase() }, { it.album.lowercase() }, { it.trackNo }, { it.title.lowercase() })
)

/**
 * Alle Titel aus dem Album von [track], in Titelreihenfolge. Die Album-ID allein
 * reicht nicht: liegt Musik lose in einem Ordner, gibt Jellyfin allen Titeln
 * darin dieselbe AlbumId, auch bei ganz verschiedenen Alben.
 */
fun albumTracks(tracks: List<Track>, track: Track): List<Track> {
    val hits = if (track.albumId.isNotEmpty()) {
        tracks.filter { it.albumId == track.albumId && it.album == track.album }
    } else {
        tracks.filter { it.album == track.album && it.artist == track.artist }
    }
    return hits.sortedWith(compareBy<Track>({ it.trackNo }, { it.title.lowercase() }))
}

/** Live-Suche: alle Wörter müssen in Titel, Interpret oder Album vorkommen. */
fun search(tracks: List<Track>, query: String): List<Track> {
    val words = query.lowercase().split(' ').filter { it.isNotBlank() }
    if (words.isEmpty()) return emptyList()
    return tracks.filter { t -> words.all { it in t.haystack } }
}

/** Lose abgelegte Titel teilen sich die AlbumId ihres Ordners - dann lieber gar kein Cover als ein falsches. */
fun dropForeignAlbumCovers(tracks: List<Track>): List<Track> {
    val names = HashMap<String, MutableSet<String>>()
    for (t in tracks) names.getOrPut(t.albumId) { mutableSetOf() }.add(t.album)
    return tracks.map {
        if (it.coverId.isNotEmpty() && it.coverId == it.albumId && (names[it.albumId]?.size ?: 0) > 1) {
            it.copy(coverId = "")
        } else {
            it
        }
    }
}
