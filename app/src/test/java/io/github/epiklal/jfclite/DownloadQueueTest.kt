package io.github.epiklal.jfclite

import io.github.epiklal.jfclite.data.Track
import io.github.epiklal.jfclite.download.DownloadQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadQueueTest {
    @get:Rule val dir = TemporaryFolder()
    private val downloaded = HashSet<String>()
    private lateinit var file: File

    @Before fun setUp() { file = File(dir.root, "queue.json") }

    private fun queue() = DownloadQueue(file, downloaded::contains)
    private fun tracks(vararg ids: String) = ids.map { Track(it, "T$it", "A", "B", 0) }
    private fun DownloadQueue.ids() = state.value.pending.keys.toList()

    @Test
    fun `adds only what is missing`() {
        downloaded += "b"
        val q = queue()
        assertEquals(2, q.add(tracks("a", "b", "c", "c")))
        assertEquals(0, q.add(tracks("a", "b")))
        assertEquals(listOf("a", "c"), q.ids())
    }

    @Test
    fun `two workers never get the same track`() {
        val q = queue().apply { add(tracks("a", "b")) }
        assertEquals("a", q.next()?.id)
        assertEquals("b", q.next()?.id)
        assertNull(q.next())
        q.release("a")
        assertEquals("a", q.next()?.id)
    }

    @Test
    fun `counts progress and starts over with the next batch`() {
        val q = queue().apply { add(tracks("a", "b")) }
        q.done(q.next()!!.id)
        assertEquals(1, q.state.value.done)
        assertEquals(2, q.state.value.total)
        q.add(tracks("c"))
        assertEquals(3, q.state.value.total)
        repeat(2) { q.done(q.next()!!.id) }
        q.add(tracks("d"))
        assertEquals(1, q.state.value.total)
    }

    @Test
    fun `a failing track goes to the end and is given up after three attempts`() {
        val q = queue().apply { add(tracks("a", "b")) }
        q.fail("a")
        assertEquals(listOf("b", "a"), q.ids())
        q.fail("a")
        q.fail("a")
        assertEquals(listOf("b"), q.ids())
        assertEquals(listOf("a"), q.state.value.failed.map { it.id })
        // "Erneut versuchen" hat wieder alle Versuche
        q.add(q.state.value.failed)
        assertTrue(q.state.value.failed.isEmpty())
        q.fail("a")
        assertTrue("a" in q)
    }

    @Test
    fun `a missing file is given up at once`() {
        val q = queue().apply { add(tracks("a")) }
        q.fail("a", forGood = true)
        assertFalse("a" in q)
        assertEquals(1, q.state.value.failed.size)
    }

    @Test
    fun `cancelled tracks do not come back`() {
        val q = queue().apply { add(tracks("a", "b")) }
        q.next()
        q.clear()
        assertFalse("a" in q)
        q.fail("a")
        q.done("a")
        assertEquals(0, q.state.value.total)
        assertTrue(queue().ids().isEmpty())
    }

    @Test
    fun `survives a restart without repeating finished tracks`() {
        val q = queue().apply { add(tracks("a", "b", "c")) }
        q.done("a")
        downloaded += "a" // Datei fertig, Warteschlange aber nicht mehr gespeichert
        val again = queue()
        assertEquals(listOf("b", "c"), again.ids())
        assertEquals(1, again.state.value.done)
        assertEquals(3, again.state.value.total)
    }

    @Test
    fun `a broken file means an empty queue`() {
        file.writeText("{kaputt")
        assertEquals(0, queue().state.value.total)
    }

    @Test
    fun `drops tracks the server no longer has`() {
        val q = queue().apply { add(tracks("a", "b")) }
        q.retain(tracks("b", "x"))
        assertEquals(listOf("b"), q.ids())
    }
}
