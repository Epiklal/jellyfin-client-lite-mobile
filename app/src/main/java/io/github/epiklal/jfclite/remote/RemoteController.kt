package io.github.epiklal.jfclite.remote

import android.os.SystemClock
import android.util.Log
import io.github.epiklal.jfclite.data.JellyfinApi
import io.github.epiklal.jfclite.data.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Geräteliste für "Wiedergabe auf ..." */
sealed interface DeviceList {
    data object Loading : DeviceList
    data object Failed : DeviceList
    data class Loaded(val sessions: List<RemoteSession>) : DeviceList
}

/** Zustand des gesteuerten Geräts, [at] = wann abgefragt (elapsedRealtime) */
data class RemoteView(val session: RemoteSession, val at: Long) {
    fun positionMs(now: Long): Long =
        extrapolatePosition(session.positionMs, session.track?.durationMs ?: 0, session.paused, now - at)
}

/**
 * Ein anderes Gerät steuern, wie Spotify Connect: alle 2 s fragen, was dort läuft, und
 * Befehle über den Server schicken. Die Wiedergabe auf dem Handy bleibt dabei, wie sie ist.
 * Abgefragt wird nur, solange die App sichtbar ist.
 */
class RemoteController(private val api: JellyfinApi, private val scope: CoroutineScope) {
    private val _devices = MutableStateFlow<DeviceList>(DeviceList.Loading)
    val devices: StateFlow<DeviceList> = _devices.asStateFlow()

    private val _target = MutableStateFlow<RemoteView?>(null)
    /** Gesteuertes Gerät; null = dieses Handy */
    val target: StateFlow<RemoteView?> = _target.asStateFlow()

    private val _lost = MutableSharedFlow<String>(extraBufferCapacity = 1)
    /** Name eines Geräts, das nicht mehr erreichbar ist (zurück zur Wiedergabe hier) */
    val lost: SharedFlow<String> = _lost.asSharedFlow()

    private data class Key(val sessionId: String, val deviceId: String)

    private val selected = MutableStateFlow<Key?>(null)
    private val visible = MutableStateFlow(false)
    private val listOpen = MutableStateFlow(false)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val outbox = Channel<suspend (String) -> Unit>(Channel.UNLIMITED)
    private val holds = Holds()

    val isActive: Boolean get() = _target.value != null

    init {
        scope.launch {
            combine(selected, visible) { key, vis -> key.takeIf { vis } }
                .distinctUntilChanged()
                .collectLatest { key -> if (key != null) pollTarget(key) }
        }
        scope.launch {
            combine(listOpen, visible) { open, vis -> open && vis }
                .distinctUntilChanged()
                .collectLatest { on -> if (on) pollList() }
        }
        // Befehle der Reihe nach, damit zweimal schnell Spulen nicht vertauscht ankommt
        scope.launch {
            for (send in outbox) {
                val id = _target.value?.session?.id ?: continue
                try {
                    withContext(Dispatchers.IO) { send(id) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "command failed", e)
                }
                // Gleich noch einmal nachsehen, damit die Anzeige schnell folgt
                scope.launch {
                    delay(REPOLL_MS)
                    wake.trySend(Unit)
                }
            }
        }
    }

    fun setVisible(value: Boolean) {
        visible.value = value
    }

    fun setListOpen(value: Boolean) {
        if (value && _devices.value is DeviceList.Failed) _devices.value = DeviceList.Loading
        listOpen.value = value
    }

    fun select(session: RemoteSession) {
        holds.clear()
        _target.value = RemoteView(session, now())
        selected.value = Key(session.id, session.deviceId)
    }

    fun selectLocal() {
        selected.value = null
        _target.value = null
        holds.clear()
    }

    private fun now() = SystemClock.elapsedRealtime()

    private suspend fun fetch(): List<RemoteSession>? = try {
        withContext(Dispatchers.IO) { api.sessions() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.i(TAG, "sessions: ${e.message}")
        null
    }

    private suspend fun pollList() {
        while (true) {
            val list = fetch()
            _devices.value = if (list != null) DeviceList.Loaded(list) else {
                if (_devices.value is DeviceList.Loaded) _devices.value else DeviceList.Failed
            }
            delay(POLL_MS)
        }
    }

    private suspend fun pollTarget(key: Key) {
        var missingSince = -1L
        while (true) {
            val list = fetch()
            val now = now()
            val found = list?.let { all ->
                all.find { it.id == key.sessionId } ?: all.find { key.deviceId.isNotEmpty() && it.deviceId == key.deviceId }
            }
            if (found != null) {
                missingSince = -1
                _target.value = RemoteView(holds.merge(found, now), now)
            } else {
                if (missingSince < 0) missingSince = now
                if (now - missingSince >= LOST_AFTER_MS) {
                    val name = _target.value?.session?.deviceName ?: ""
                    selectLocal()
                    _lost.tryEmit(name)
                    return
                }
            }
            withTimeoutOrNull(POLL_MS) { wake.receive() }
        }
    }

    private fun send(block: suspend JellyfinApi.(sessionId: String) -> Unit) {
        if (_target.value == null) return
        outbox.trySend { id -> api.block(id) }
    }

    /** Anzeige sofort ändern, bevor die Antwort vom Server kommt */
    private fun update(change: (RemoteSession, Long) -> RemoteSession) {
        val view = _target.value ?: return
        val now = now()
        val s = view.session.copy(positionMs = view.positionMs(now))
        _target.value = RemoteView(change(s, now), now)
    }

    // --- Befehle -----------------------------------------------------------

    fun playPause() {
        val s = _target.value?.session ?: return
        val pause = !s.paused
        update { cur, now -> holds.paused(pause, now); cur.copy(paused = pause) }
        send { sendPlaystate(it, if (pause) "Pause" else "Unpause") }
    }

    fun next() = send { sendPlaystate(it, "NextTrack") }

    fun previous() = send { sendPlaystate(it, "PreviousTrack") }

    fun seek(positionMs: Long) {
        update { cur, now ->
            holds.seek(cur.track?.id, positionMs, now)
            cur.copy(positionMs = positionMs)
        }
        send { sendSeek(it, positionMs) }
    }

    /** [first]: der Titel, der gleich laufen soll, für die Anzeige bis zur Bestätigung */
    fun play(ids: List<String>, startIndex: Int, first: Track?, startPositionMs: Long? = null) {
        if (ids.isEmpty()) return
        if (first != null) {
            val start = startPositionMs ?: 0
            update { cur, now -> holds.track(first, start, now); cur.copy(track = first, positionMs = start, paused = false) }
        }
        send { sendPlay(it, ids, startIndex, startPositionMs) }
    }

    fun setVolume(percent: Int) {
        val s = _target.value?.session ?: return
        val p = percent.coerceIn(0, 100)
        update { cur, now -> holds.volume(p, s.volume, now); cur.copy(volume = p) }
        send { sendCommand(it, "SetVolume", mapOf("Volume" to p.toString())) }
    }

    /** Lautstärketasten: eine Stufe auf dem anderen Gerät (dessen Schrittweite) */
    fun volumeStep(up: Boolean) {
        val s = _target.value?.session ?: return
        if (s.canStepVolume) {
            s.volume?.let { v ->
                val guess = (v + if (up) STEP_GUESS else -STEP_GUESS).coerceIn(0, 100)
                update { cur, now -> holds.volume(guess, v, now); cur.copy(volume = guess) }
            }
            send { sendCommand(it, if (up) "VolumeUp" else "VolumeDown") }
        } else if (s.canSetVolume && s.volume != null) {
            setVolume(s.volume + if (up) STEP_GUESS else -STEP_GUESS)
        }
    }

    fun toggleMute() {
        val s = _target.value?.session ?: return
        val mute = !s.muted
        update { cur, now -> holds.muted(mute, now); cur.copy(muted = mute) }
        // Gezielt statt umschalten: war der angezeigte Zustand veraltet, landet Umschalten falsch herum
        val command = when {
            mute && "Mute" in s.supportedCommands -> "Mute"
            !mute && "Unmute" in s.supportedCommands -> "Unmute"
            else -> "ToggleMute"
        }
        send { sendCommand(it, command) }
    }

    private companion object {
        const val TAG = "JfcRemote"
        const val POLL_MS = 2_000L
        const val REPOLL_MS = 700L
        const val LOST_AFTER_MS = 6_000L
        const val STEP_GUESS = 5
    }
}
