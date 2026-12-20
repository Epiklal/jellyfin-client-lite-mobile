package io.github.epiklal.jfclite

import io.github.epiklal.jfclite.data.Track
import io.github.epiklal.jfclite.remote.Holds
import io.github.epiklal.jfclite.remote.MuteMode
import io.github.epiklal.jfclite.remote.PlayMode
import io.github.epiklal.jfclite.remote.PlaystateCommand
import io.github.epiklal.jfclite.remote.RemoteMessage
import io.github.epiklal.jfclite.remote.RemoteSession
import io.github.epiklal.jfclite.remote.extrapolatePosition
import io.github.epiklal.jfclite.remote.indexToVolume
import io.github.epiklal.jfclite.remote.parseRemoteMessage
import io.github.epiklal.jfclite.remote.playWindow
import io.github.epiklal.jfclite.remote.startIndexFor
import io.github.epiklal.jfclite.remote.volumeToIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteProtocolTest {
    // --- Nachrichten vom Server (Formen wie mit Jellyfin 12.4 beobachtet) ---

    @Test
    fun `keep alive interval`() {
        assertEquals(RemoteMessage.ForceKeepAlive(60), parseRemoteMessage("""{"MessageType":"ForceKeepAlive","Data":60}"""))
    }

    @Test
    fun `play now with start index and position`() {
        val msg = parseRemoteMessage(
            """{"MessageType":"Play","Data":{"ItemIds":["a","b","c"],"PlayCommand":"PlayNow","StartIndex":1,""" +
                """"StartPositionTicks":300000000,"ControllingUserId":"u"}}""",
        )
        assertEquals(RemoteMessage.Play(listOf("a", "b", "c"), PlayMode.NOW, 1, 30_000), msg)
    }

    @Test
    fun `play commands map to modes, instant mix plays now`() {
        fun mode(cmd: String) = (parseRemoteMessage("""{"MessageType":"Play","Data":{"ItemIds":["a"],"PlayCommand":"$cmd"}}""") as RemoteMessage.Play).mode
        assertEquals(PlayMode.NOW, mode("PlayNow"))
        assertEquals(PlayMode.NEXT, mode("PlayNext"))
        assertEquals(PlayMode.LAST, mode("PlayLast"))
        assertEquals(PlayMode.SHUFFLE, mode("PlayShuffle"))
        assertEquals(PlayMode.NOW, mode("PlayInstantMix"))
    }

    @Test
    fun `play without optional fields starts at the beginning`() {
        val msg = parseRemoteMessage("""{"MessageType":"Play","Data":{"ItemIds":["a"],"PlayCommand":"PlayNow"}}""") as RemoteMessage.Play
        assertEquals(0, msg.startIndex)
        assertNull(msg.startPositionMs)
    }

    @Test
    fun `play without ids is ignored`() {
        assertNull(parseRemoteMessage("""{"MessageType":"Play","Data":{"ItemIds":[],"PlayCommand":"PlayNow"}}"""))
    }

    @Test
    fun `playstate commands`() {
        fun cmd(name: String) = (parseRemoteMessage("""{"MessageType":"Playstate","Data":{"Command":"$name"}}""") as? RemoteMessage.Playstate)?.command
        assertEquals(PlaystateCommand.PLAY_PAUSE, cmd("PlayPause"))
        assertEquals(PlaystateCommand.PAUSE, cmd("Pause"))
        assertEquals(PlaystateCommand.UNPAUSE, cmd("Unpause"))
        assertEquals(PlaystateCommand.STOP, cmd("Stop"))
        assertEquals(PlaystateCommand.NEXT, cmd("NextTrack"))
        assertEquals(PlaystateCommand.PREVIOUS, cmd("PreviousTrack"))
        assertEquals(PlaystateCommand.REWIND, cmd("Rewind"))
        assertEquals(PlaystateCommand.FAST_FORWARD, cmd("FastForward"))
        assertNull(cmd("Explode"))
    }

    @Test
    fun `seek carries the position, seek without one is ignored`() {
        assertEquals(
            RemoteMessage.Playstate(PlaystateCommand.SEEK, 61_500),
            parseRemoteMessage("""{"MessageType":"Playstate","Data":{"Command":"Seek","SeekPositionTicks":615000000}}"""),
        )
        assertNull(parseRemoteMessage("""{"MessageType":"Playstate","Data":{"Command":"Seek"}}"""))
    }

    @Test
    fun `general commands have their arguments as strings`() {
        assertEquals(
            RemoteMessage.SetVolume(42),
            parseRemoteMessage("""{"MessageType":"GeneralCommand","Data":{"Name":"SetVolume","Arguments":{"Volume":"42"}}}"""),
        )
        assertEquals(
            RemoteMessage.SetVolume(100),
            parseRemoteMessage("""{"MessageType":"GeneralCommand","Data":{"Name":"SetVolume","Arguments":{"Volume":"250"}}}"""),
        )
        assertEquals(RemoteMessage.VolumeStep(true), parseRemoteMessage("""{"MessageType":"GeneralCommand","Data":{"Name":"VolumeUp"}}"""))
        assertEquals(RemoteMessage.VolumeStep(false), parseRemoteMessage("""{"MessageType":"GeneralCommand","Data":{"Name":"VolumeDown","Arguments":{}}}"""))
        assertEquals(RemoteMessage.Mute(MuteMode.TOGGLE), parseRemoteMessage("""{"MessageType":"GeneralCommand","Data":{"Name":"ToggleMute"}}"""))
        assertEquals(RemoteMessage.Mute(MuteMode.UNMUTE), parseRemoteMessage("""{"MessageType":"GeneralCommand","Data":{"Name":"Unmute"}}"""))
        assertEquals(
            RemoteMessage.DisplayMessage("Hallo", "Abendessen!", 5000),
            parseRemoteMessage(
                """{"MessageType":"GeneralCommand","Data":{"Name":"DisplayMessage","Arguments":""" +
                    """{"Header":"Hallo","Text":"Abendessen!","TimeoutMs":"5000"}}}""",
            ),
        )
        assertNull(parseRemoteMessage("""{"MessageType":"GeneralCommand","Data":{"Name":"SetVolume","Arguments":{"Volume":"laut"}}}"""))
    }

    @Test
    fun `other messages and garbage are ignored`() {
        assertNull(parseRemoteMessage("""{"MessageType":"KeepAlive"}"""))
        assertNull(parseRemoteMessage("""{"MessageType":"UserDataChanged","Data":{"UserId":"u","UserDataList":[]}}"""))
        assertNull(parseRemoteMessage("""{"MessageType":"GeneralCommand","Data":{"Name":"SetRepeatMode"}}"""))
        assertNull(parseRemoteMessage("not json"))
        assertNull(parseRemoteMessage("[1,2]"))
    }

    // --- Abspielen ---------------------------------------------------------

    @Test
    fun `start index follows the id when some ids could not be played`() {
        // "b" gibt es nicht mehr: gewollt war "c", das ist jetzt an Stelle 1
        assertEquals(1, startIndexFor(listOf("a", "b", "c"), 2, listOf("a", "c")))
        assertEquals(0, startIndexFor(listOf("a", "b"), 0, listOf("a", "b")))
        // Album statt Titeln: Index bleibt, wenn er passt
        assertEquals(3, startIndexFor(listOf("album"), 3, listOf("t1", "t2", "t3", "t4")))
        assertEquals(1, startIndexFor(listOf("a", "b", "c"), 7, listOf("a", "b")))
        assertEquals(0, startIndexFor(listOf("a"), 0, emptyList()))
    }

    @Test
    fun `play window keeps short lists whole and caps long ones at the tapped track`() {
        val album = (1..12).map { "t$it" }
        assertEquals(album to 4, playWindow(album, 4))
        val library = (0 until 500).map { "t$it" }
        val (ids, start) = playWindow(library, 450)
        assertEquals(50, ids.size)
        assertEquals("t450", ids[start])
        val (ids2, start2) = playWindow(library, 10)
        assertEquals(100, ids2.size)
        assertEquals("t10", ids2[start2])
    }

    // --- Anzeige eines anderen Geräts --------------------------------------

    @Test
    fun `position counts up while playing, stops at the end and while paused`() {
        assertEquals(12_500, extrapolatePosition(10_000, 200_000, paused = false, elapsedMs = 2_500))
        assertEquals(10_000, extrapolatePosition(10_000, 200_000, paused = true, elapsedMs = 2_500))
        assertEquals(200_000, extrapolatePosition(199_000, 200_000, paused = false, elapsedMs = 5_000))
        assertEquals(15_000, extrapolatePosition(10_000, 0, paused = false, elapsedMs = 5_000))
    }

    @Test
    fun `volume maps to android steps and back`() {
        assertEquals(0, volumeToIndex(0, 15))
        assertEquals(15, volumeToIndex(100, 15))
        assertEquals(6, volumeToIndex(42, 15))
        assertEquals(40, indexToVolume(6, 15))
        assertEquals(100, indexToVolume(25, 25))
        assertEquals(0, indexToVolume(3, 0))
        for (i in 0..15) assertEquals(i, volumeToIndex(indexToVolume(i, 15), 15))
    }

    private val track = Track("t1", "Lied", "X", "A", durationTicks = 2_000_000_000)

    private fun session(paused: Boolean = false, pos: Long = 10_000, volume: Int? = 50, t: Track? = track) = RemoteSession(
        id = "s", deviceId = "d", deviceName = "PC", client = "c", userName = "u", supportedCommands = emptySet(),
        track = t, positionMs = pos, paused = paused, volume = volume, muted = false,
    )

    @Test
    fun `own pause holds until the server agrees`() {
        val holds = Holds()
        holds.paused(true, now = 1_000)
        // Server weiß es noch nicht
        assertEquals(true, holds.merge(session(paused = false), now = 1_700).paused)
        // jetzt schon: Hold ist erledigt, spätere Änderungen vom Server zählen wieder
        assertEquals(true, holds.merge(session(paused = true), now = 2_500).paused)
        assertEquals(false, holds.merge(session(paused = false), now = 3_000).paused)
    }

    @Test
    fun `holds expire when the other device ignores the command`() {
        val holds = Holds()
        holds.paused(true, now = 0)
        assertEquals(false, holds.merge(session(paused = false), now = Holds.HOLD_MS + 1).paused)
    }

    @Test
    fun `volume hold ends with any new value from the server`() {
        val holds = Holds()
        holds.volume(55, before = 50, now = 0)
        assertEquals(55, holds.merge(session(volume = 50), now = 500).volume)
        // Gerät hat in eigenen Stufen gerundet
        assertEquals(53, holds.merge(session(volume = 53), now = 1_000).volume)
    }

    @Test
    fun `seek hold until the reported position is close`() {
        val holds = Holds()
        holds.seek("t1", 120_000, now = 0)
        assertEquals(121_000, holds.merge(session(pos = 12_000), now = 1_000).positionMs)
        assertEquals(122_200, holds.merge(session(pos = 122_200), now = 2_000).positionMs)
    }

    @Test
    fun `requested track shows until the server reports it`() {
        val holds = Holds()
        val next = Track("t2", "Anderes", "Y", "B", durationTicks = 1_000_000_000)
        holds.track(next, 0, now = 0)
        val shown = holds.merge(session(paused = true), now = 800)
        assertEquals("t2", shown.track?.id)
        assertEquals(false, shown.paused)
        assertEquals(800, shown.positionMs)
        assertEquals("t2", holds.merge(session(t = next, pos = 1_000), now = 1_500).track?.id)
        assertEquals("t1", holds.merge(session(), now = 2_000).track?.id)
    }
}
