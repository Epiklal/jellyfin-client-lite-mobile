package io.github.epiklal.jfclite

import io.github.epiklal.jfclite.data.Track
import io.github.epiklal.jfclite.data.albumTracks
import io.github.epiklal.jfclite.data.cleanTag
import io.github.epiklal.jfclite.data.dropForeignAlbumCovers
import io.github.epiklal.jfclite.data.formatDuration
import io.github.epiklal.jfclite.data.search
import io.github.epiklal.jfclite.data.shuffled
import io.github.epiklal.jfclite.data.sortedTracks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TrackTest {
    private fun t(id: String, artist: String, album: String = "A", no: Int = 0, albumId: String = "", cover: String = "") =
        Track(id, "Title $id", artist, album, 1_800_000_000, albumId, no, cover)

    @Test
    fun shuffleKeepsAllTracks() {
        val tracks = (1..200).map { t("$it", "artist${it % 13}") }
        val result = shuffled(tracks, Random(1))
        assertEquals(tracks.map { it.id }.sorted(), result.map { it.id }.sorted())
    }

    @Test
    fun shuffleSeparatesArtists() {
        repeat(20) { seed ->
            val tracks = (1..60).map { t("$it", "artist${it % 6}") }
            val result = shuffled(tracks, Random(seed))
            val repeats = result.zipWithNext().count { (a, b) -> a.artist == b.artist }
            assertEquals("seed $seed", 0, repeats)
        }
    }

    @Test
    fun shuffleWithOneDominantArtistOnlyRepeatsAtTheEnd() {
        val tracks = (1..10).map { t("a$it", "big") } + (1..3).map { t("b$it", "small$it") }
        val result = shuffled(tracks, Random(3))
        assertEquals(13, result.size)
        // höchstens die zwangsläufigen Wiederholungen (10 Titel, 3 Lücken)
        assertTrue(result.zipWithNext().count { (a, b) -> a.artist == b.artist } <= 6)
    }

    @Test
    fun sortedByArtistAlbumTrack() {
        val tracks = listOf(t("3", "b", "x", 2), t("1", "a", "y", 1), t("2", "b", "x", 1))
        assertEquals(listOf("1", "2", "3"), sortedTracks(tracks).map { it.id })
    }

    @Test
    fun albumTracksSplitByNameWhenFolderSharesAlbumId() {
        val tracks = listOf(
            t("1", "a", "One", 2, albumId = "folder"),
            t("2", "b", "Two", 1, albumId = "folder"),
            t("3", "a", "One", 1, albumId = "folder"),
        )
        assertEquals(listOf("3", "1"), albumTracks(tracks, tracks[0]).map { it.id })
    }

    @Test
    fun foreignAlbumCoverDropped() {
        val tracks = listOf(
            t("1", "a", "One", albumId = "folder", cover = "folder"),
            t("2", "b", "Two", albumId = "folder", cover = "folder"),
            t("3", "c", "Three", albumId = "real", cover = "real"),
        )
        assertEquals(listOf("", "", "real"), dropForeignAlbumCovers(tracks).map { it.coverId })
    }

    @Test
    fun searchMatchesAllWordsAcrossFields() {
        val tracks = listOf(t("1", "Daft Punk", "Discovery"), t("2", "Daft Punk", "Homework"), t("3", "Other", "Discovery"))
        assertEquals(listOf("1"), search(tracks, "daft disc").map { it.id })
        assertEquals(emptyList<Track>(), search(tracks, "  "))
    }

    @Test
    fun controlCharsRemoved() {
        assertEquals("a b", cleanTag("a\u001bb"))
        assertEquals("abc", cleanTag("\u202eabc"))
    }

    @Test
    fun durationFormat() {
        assertEquals("3:05", formatDuration(185_000))
        assertEquals("0:00", formatDuration(-5))
    }
}
