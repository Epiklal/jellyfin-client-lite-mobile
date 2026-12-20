package io.github.epiklal.jfclite.remote

import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import io.github.epiklal.jfclite.Graph
import io.github.epiklal.jfclite.QueueSource
import io.github.epiklal.jfclite.data.Login
import io.github.epiklal.jfclite.data.Track
import io.github.epiklal.jfclite.data.shuffled
import io.github.epiklal.jfclite.playback.PlaybackService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException

/**
 * Macht das Handy für andere Geräte steuerbar: hält einen WebSocket zum Server offen,
 * solange der App-Prozess lebt (und die Einstellung an ist), meldet die Fähigkeiten an und
 * spielt ab, was dort gewählt wird. Lebt im [Graph], nicht im Wiedergabe-Dienst: ein
 * Abspiel-Befehl muss auch ankommen, wenn noch nie etwas lief. Abgespielt wird über einen
 * MediaController, wie aus der Oberfläche.
 *
 * Friert Android die App im Hintergrund ein (nichts läuft, App zu), bricht die Verbindung
 * ab und das Handy verschwindet aus den Listen der anderen, bis die App wieder läuft.
 */
class RemoteReceiver(private val app: Context, private val scope: CoroutineScope) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val commands = Channel<RemoteMessage>(Channel.UNLIMITED)

    private val _connected = MutableStateFlow(false)
    /** WebSocket offen und Fähigkeiten gemeldet: andere Geräte sehen dieses Handy */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    @Volatile private var lastNetwork: Any? = null

    private var controller: MediaController? = null
    private var releaseJob: Job? = null

    private sealed interface SocketEvent {
        data object Open : SocketEvent
        data class Message(val text: String) : SocketEvent
        data object Closed : SocketEvent
        data object KeepAliveDue : SocketEvent
        data object NetworkChanged : SocketEvent
    }

    fun start() {
        scope.launch {
            combine(Graph.settings.login, Graph.settings.prefs) { login, prefs -> login.takeIf { prefs.allowRemoteControl } }
                .distinctUntilChanged()
                .collectLatest { login ->
                    if (login != null) keepConnected(login)
                }
        }
        // Befehle nacheinander: "Abspielen" mit Titelsuche auf dem Server soll nicht von
        // einem "Pause" danach überholt werden
        scope.launch {
            for (msg in commands) {
                try {
                    apply(msg)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "command failed: $msg", e)
                }
            }
        }
    }

    /**
     * Netz (wieder) da. Vom System-Thread aufgerufen. Ein neues Netz heißt meist, dass die
     * alte Verbindung tot ist, auch wenn sie es noch nicht gemerkt hat: dann neu verbinden.
     */
    fun networkAvailable(network: Any) {
        val changed = lastNetwork != null && network != lastNetwork
        lastNetwork = network
        if (!_connected.value || changed) wake.trySend(Unit)
    }

    private enum class End { FAILED, CLOSED, NETWORK_CHANGED }

    private suspend fun keepConnected(login: Login) {
        var backoff = MIN_BACKOFF_MS
        try {
            while (true) {
                val end = try {
                    runSocket(login)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "socket failed", e)
                    End.FAILED
                } finally {
                    _connected.value = false
                }
                if (end == End.NETWORK_CHANGED) {
                    delay(NETWORK_SETTLE_MS) // das neue Netz braucht oft einen Moment, bis es trägt
                    backoff = MIN_BACKOFF_MS
                    continue
                }
                if (end == End.CLOSED) backoff = MIN_BACKOFF_MS
                withTimeoutOrNull(backoff) { wake.receive() }
                backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        } finally {
            releaseController()
        }
    }

    /** Eine Verbindung, bis sie abbricht. */
    private suspend fun runSocket(login: Login): End {
        val api = Graph.api
        api.use(login)
        val events = Channel<SocketEvent>(Channel.UNLIMITED)
        val request = Request.Builder()
            .url(api.socketUrl())
            .header("Authorization", api.authHeader(login.token))
            .build()
        val ws = Graph.http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                events.trySend(SocketEvent.Open)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                events.trySend(SocketEvent.Message(text))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                events.trySend(SocketEvent.Closed)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                events.trySend(SocketEvent.Closed)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.i(TAG, "socket failure: ${response?.code ?: t.message}")
                events.trySend(SocketEvent.Closed)
            }
        })
        try {
            if (withTimeoutOrNull(OPEN_TIMEOUT_MS) { events.receive() } != SocketEvent.Open) return End.FAILED
            // Erst mit offenem Socket zählen die Fähigkeiten; nach jedem Neuverbinden wieder
            withContext(Dispatchers.IO) { api.postCapabilities() }
            Log.i(TAG, "connected")
            _connected.value = true
            wake.tryReceive() // altes "Netz wieder da" gilt nicht für diese Verbindung

            var interval = DEFAULT_KEEP_ALIVE_MS
            var lastSent = now()
            var lastHeard = now()
            while (true) {
                if (now() - lastHeard > interval * 3 + 10_000) {
                    Log.i(TAG, "server silent, reconnecting")
                    return End.CLOSED
                }
                val wait = (lastSent + interval - now()).coerceAtLeast(0)
                val event = withTimeoutOrNull(wait) {
                    select<SocketEvent> {
                        events.onReceive { it }
                        wake.onReceive { SocketEvent.NetworkChanged }
                    }
                } ?: SocketEvent.KeepAliveDue
                when (event) {
                    SocketEvent.KeepAliveDue -> {
                        ws.send(KEEP_ALIVE_MESSAGE)
                        lastSent = now()
                    }
                    SocketEvent.NetworkChanged -> {
                        Log.i(TAG, "network changed, reconnecting")
                        return End.NETWORK_CHANGED
                    }
                    SocketEvent.Closed -> return End.CLOSED
                    SocketEvent.Open -> {}
                    is SocketEvent.Message -> {
                        lastHeard = now()
                        when (val msg = parseRemoteMessage(event.text)) {
                            null -> {}
                            is RemoteMessage.ForceKeepAlive -> {
                                // Der Server will alle n s etwas hören: doppelt so oft schicken
                                interval = (msg.seconds * 1000L / 2).coerceAtLeast(5_000)
                                ws.send(KEEP_ALIVE_MESSAGE)
                                lastSent = now()
                            }
                            else -> commands.trySend(msg)
                        }
                    }
                }
            }
        } finally {
            ws.cancel()
        }
    }

    private fun now() = SystemClock.elapsedRealtime()

    // --- Befehle ausführen -------------------------------------------------

    private suspend fun apply(msg: RemoteMessage) {
        Log.i(TAG, "command $msg")
        val volume = Graph.volume
        when (msg) {
            is RemoteMessage.Play -> play(msg)
            is RemoteMessage.Playstate -> playstate(msg)
            is RemoteMessage.SetVolume -> volume.set(msg.percent)
            is RemoteMessage.VolumeStep -> volume.step(msg.up)
            is RemoteMessage.Mute -> when (msg.mode) {
                MuteMode.MUTE -> volume.setMuted(true)
                MuteMode.UNMUTE -> volume.setMuted(false)
                MuteMode.TOGGLE -> volume.toggleMute()
            }
            is RemoteMessage.DisplayMessage -> {
                val text = listOf(msg.header, msg.text).filter { it.isNotEmpty() }.joinToString("\n")
                val long = (msg.timeoutMs ?: 0) > 3_000
                Toast.makeText(app, text, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            }
            is RemoteMessage.ForceKeepAlive -> {}
        }
    }

    private suspend fun play(msg: RemoteMessage.Play) {
        val tracks = resolve(msg.itemIds)
        if (tracks.isEmpty()) {
            Log.w(TAG, "nothing playable in ${msg.itemIds.size} ids")
            return
        }
        val c = controller() ?: return
        val items = tracks.map { Graph.requestItem(it) }
        if ((msg.mode == PlayMode.NEXT || msg.mode == PlayMode.LAST) && c.mediaItemCount > 0) {
            if (msg.mode == PlayMode.NEXT) c.addMediaItems(c.currentMediaItemIndex + 1, items) else c.addMediaItems(items)
            return
        }
        val list = if (msg.mode == PlayMode.SHUFFLE) shuffled(tracks) else tracks
        val start = if (msg.mode == PlayMode.SHUFFLE) 0 else startIndexFor(msg.itemIds, msg.startIndex, list.map { it.id })
        Graph.source.value = QueueSource.Remote
        c.setMediaItems(list.map { Graph.requestItem(it) }, start, msg.startPositionMs ?: 0)
        c.prepare()
        c.play()
    }

    /** IDs zu Titeln: erst aus der Bibliothek, Unbekanntes (und Alben, Playlists, ...) vom Server */
    private suspend fun resolve(ids: List<String>): List<Track> {
        val library = Graph.library
        if (library.tracks.value.isEmpty()) library.start() // App lief noch nicht richtig (nur der Prozess)
        val known = ids.mapNotNull { library.find(it) }
        if (known.size == ids.size) return known
        val fetched = try {
            withContext(Dispatchers.IO) { Graph.api.tracksForIds(ids) }
        } catch (e: IOException) {
            Log.w(TAG, "could not look up ids", e)
            return known
        }
        // Bekannte Titel aus der Bibliothek nehmen: dort sind falsche Ordner-Cover schon aussortiert
        val tracks = fetched.map { library.find(it.id) ?: it }
        library.addExtra(tracks)
        return tracks
    }

    private suspend fun playstate(msg: RemoteMessage.Playstate) {
        val c = controller() ?: return
        when (msg.command) {
            // "Stop" vom anderen Gerät: anhalten reicht, die Warteschlange bleibt
            PlaystateCommand.STOP, PlaystateCommand.PAUSE -> c.pause()
            PlaystateCommand.UNPAUSE -> resume(c)
            PlaystateCommand.PLAY_PAUSE -> if (c.playWhenReady && c.mediaItemCount > 0) c.pause() else resume(c)
            PlaystateCommand.NEXT -> c.seekToNext()
            PlaystateCommand.PREVIOUS -> c.seekToPrevious()
            PlaystateCommand.SEEK -> msg.seekPositionMs?.let { c.seekTo(it) }
            PlaystateCommand.REWIND -> c.seekTo((c.currentPosition - REWIND_MS).coerceAtLeast(0))
            PlaystateCommand.FAST_FORWARD -> {
                val target = c.currentPosition + FAST_FORWARD_MS
                if (c.duration > 0 && target >= c.duration) c.seekToNext() else c.seekTo(target)
            }
        }
    }

    /** Weiter, oder bei leerer Warteschlange die Bibliothek starten (wie der Knopf in der App) */
    private fun resume(c: MediaController) {
        if (c.mediaItemCount == 0) {
            val tracks = Graph.order.value.ifEmpty { Graph.newOrder() }
            if (tracks.isEmpty()) return
            Graph.source.value = QueueSource.Library
            c.setMediaItems(tracks.map { Graph.requestItem(it) }, 0, 0)
        }
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        c.play()
    }

    /**
     * Verbindung zum Wiedergabe-Dienst, nur solange Befehle kommen: eine dauerhafte würde den
     * Dienst am Leben halten, auch wenn die App weggewischt wurde und nichts mehr spielt.
     */
    private suspend fun controller(): MediaController? {
        releaseJob?.cancel()
        val c = controller?.takeIf { it.isConnected } ?: try {
            val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
            MediaController.Builder(app, token).buildAsync().await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "no connection to playback service", e)
            return null
        }
        controller = c
        releaseJob = scope.launch {
            delay(CONTROLLER_IDLE_MS)
            controller?.release()
            controller = null
        }
        return c
    }

    private fun releaseController() {
        releaseJob?.cancel()
        releaseJob = null
        controller?.release()
        controller = null
    }

    private companion object {
        const val TAG = "JfcRemote"
        const val MIN_BACKOFF_MS = 5_000L
        const val MAX_BACKOFF_MS = 60_000L
        const val OPEN_TIMEOUT_MS = 20_000L
        const val DEFAULT_KEEP_ALIVE_MS = 30_000L
        const val CONTROLLER_IDLE_MS = 60_000L
        const val NETWORK_SETTLE_MS = 1_500L
        const val REWIND_MS = 10_000L
        const val FAST_FORWARD_MS = 30_000L
    }
}
