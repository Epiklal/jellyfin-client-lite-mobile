package io.github.epiklal.jfclite.playback

import androidx.media3.common.Player
import io.github.epiklal.jfclite.Graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.math.abs

/**
 * Meldet Jellyfin, was gerade läuft - wie die offiziellen Apps (und wie
 * reporting.py im Desktop-Player): Titelstart, Titelende, Pause/Fortsetzen,
 * Spulen, Lautstärke und sonst alle 10 s ein Zwischenstand. Ist der Server weg,
 * wird erst nach 30 s wieder versucht.
 *
 * Steuert ein anderes Gerät dieses Handy, sieht es nur diese Meldungen: deshalb
 * gehen Änderungen am Player sofort raus, nicht erst beim nächsten Takt.
 */
class Reporter(private val player: Player, private val scope: CoroutineScope) {
    private var job: Job? = null

    private var sentId: String? = null
    private var session = ""
    private var sentPaused = false
    private var sentPos = 0L
    private var sentAt = 0L
    private var sentVolume = -1
    private var sentMuted = false
    private var lastPos = 0L
    private var nextTry = 0L

    private val wake = Channel<Unit>(Channel.CONFLATED)

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                )
            ) {
                wake.trySend(Unit)
            }
        }
    }

    private data class Want(val id: String, val pos: Long, val paused: Boolean, val volume: Int, val muted: Boolean)

    fun start() {
        player.addListener(listener)
        job = scope.launch {
            while (isActive) {
                tick()
                if (withTimeoutOrNull(1000) { wake.receive() } != null) {
                    delay(150) // mehrere Ereignisse auf einmal (Titelwechsel) in einer Meldung
                }
            }
        }
    }

    /** Liest den Zustand auf dem Main-Thread, meldet auf IO. */
    private suspend fun tick() {
        val want = withContext(Dispatchers.Main) {
            val item = player.currentMediaItem
            val active = player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING
            if (item == null || !active || !Graph.settings.prefs.value.reportPlayback) null
            else Want(item.mediaId, player.currentPosition, !player.playWhenReady, Graph.volume.percent(), Graph.volume.muted())
        }
        withContext(Dispatchers.IO) { send(want) }
    }

    private fun now() = System.nanoTime() / 1_000_000

    private fun send(want: Want?) {
        val api = Graph.api
        val now = now()
        try {
            val sent = sentId
            if (sent != null && (want == null || want.id != sent)) {
                // vorher austragen: schlägt das fehl, soll es den nächsten Titel nicht blockieren
                sentId = null
                api.reportStopped(sent, lastPos, session)
            }
            if (want == null || now < nextTry) return
            if (sentId == null) {
                session = UUID.randomUUID().toString().replace("-", "")
                api.reportPlaying(want.id, want.pos, want.paused, want.volume, want.muted, session)
                sentId = want.id
            } else {
                val expected = sentPos + if (sentPaused) 0 else now - sentAt
                val event = when {
                    want.paused != sentPaused -> if (want.paused) "pause" else "unpause"
                    want.volume != sentVolume || want.muted != sentMuted -> "volumechange"
                    abs(want.pos - expected) > SEEK_TOLERANCE_MS || now - sentAt >= PROGRESS_INTERVAL_MS -> "timeupdate"
                    else -> ""
                }
                if (event.isEmpty()) {
                    lastPos = want.pos
                    return
                }
                api.reportProgress(want.id, want.pos, want.paused, want.volume, want.muted, session, event)
            }
            sentPaused = want.paused
            sentVolume = want.volume
            sentMuted = want.muted
            sentPos = want.pos
            sentAt = now
            lastPos = want.pos
        } catch (e: Exception) {
            // Server nicht erreichbar, Token abgelaufen, ... - die Musik läuft weiter
            nextTry = now + RETRY_INTERVAL_MS
        }
    }

    /** Beim Beenden den laufenden Titel noch als beendet melden. */
    fun stop() {
        player.removeListener(listener)
        job?.cancel()
        val sent = sentId ?: return
        sentId = null
        val pos = lastPos
        val sess = session
        scope.launch(Dispatchers.IO + NonCancellable) {
            try {
                Graph.api.reportStopped(sent, pos, sess)
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val PROGRESS_INTERVAL_MS = 10_000L
        const val RETRY_INTERVAL_MS = 30_000L
        const val SEEK_TOLERANCE_MS = 3_000L
    }
}
