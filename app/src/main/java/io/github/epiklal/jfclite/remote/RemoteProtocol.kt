package io.github.epiklal.jfclite.remote

import io.github.epiklal.jfclite.data.Track
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.min

/*
 * Fernsteuerung über Jellyfin (wie "Wiedergabe auf ..." in den offiziellen Apps):
 * Der Server reicht Befehle anderer Geräte über den WebSocket /socket weiter, zurück
 * kommt nur, was die normalen Wiedergabe-Meldungen ohnehin sagen. Hier steht, was
 * ohne Netz und Android geht, damit es sich testen lässt.
 */

/** Befehle, die dieses Handy annimmt (so an den Server gemeldet) */
val SUPPORTED_COMMANDS = listOf(
    "SetVolume", "VolumeUp", "VolumeDown", "Mute", "Unmute", "ToggleMute", "DisplayMessage", "PlayState", "Play",
)

/** Für POST /Sessions/Capabilities/Full */
val CAPABILITIES: JsonObject = buildJsonObject {
    putJsonArray("PlayableMediaTypes") { add("Audio") }
    putJsonArray("SupportedCommands") { SUPPORTED_COMMANDS.forEach { add(it) } }
    put("SupportsMediaControl", true)
    put("SupportsPersistentIdentifier", false)
}

const val KEEP_ALIVE_MESSAGE = """{"MessageType":"KeepAlive"}"""

/** Mehr IDs passen nicht sicher in die Adresse eines Abspiel-Befehls */
const val MAX_PLAY_IDS = 100

enum class PlayMode { NOW, NEXT, LAST, SHUFFLE }

enum class PlaystateCommand { STOP, PAUSE, UNPAUSE, PLAY_PAUSE, NEXT, PREVIOUS, SEEK, REWIND, FAST_FORWARD }

enum class MuteMode { MUTE, UNMUTE, TOGGLE }

/** Was über den WebSocket kommt und uns etwas angeht; alles andere wird ignoriert. */
sealed interface RemoteMessage {
    /** Der Server will spätestens alle [seconds] s ein Lebenszeichen. */
    data class ForceKeepAlive(val seconds: Int) : RemoteMessage

    data class Play(
        val itemIds: List<String>,
        val mode: PlayMode,
        val startIndex: Int,
        val startPositionMs: Long?,
    ) : RemoteMessage

    data class Playstate(val command: PlaystateCommand, val seekPositionMs: Long? = null) : RemoteMessage

    /** 0..100 */
    data class SetVolume(val percent: Int) : RemoteMessage

    data class VolumeStep(val up: Boolean) : RemoteMessage

    data class Mute(val mode: MuteMode) : RemoteMessage

    data class DisplayMessage(val header: String, val text: String, val timeoutMs: Long?) : RemoteMessage
}

private val json = Json { ignoreUnknownKeys = true }

fun parseRemoteMessage(text: String): RemoteMessage? {
    val root = try {
        json.parseToJsonElement(text) as? JsonObject
    } catch (_: Exception) {
        null
    } ?: return null
    val data = root["Data"]
    return when (root.string("MessageType")) {
        "ForceKeepAlive" -> (data as? JsonPrimitive)?.contentOrNull()?.toDoubleOrNull()?.toInt()
            ?.takeIf { it > 0 }?.let { RemoteMessage.ForceKeepAlive(it) }
        "Play" -> (data as? JsonObject)?.let(::parsePlay)
        "Playstate" -> (data as? JsonObject)?.let(::parsePlaystate)
        "GeneralCommand" -> (data as? JsonObject)?.let(::parseGeneralCommand)
        else -> null
    }
}

private fun parsePlay(data: JsonObject): RemoteMessage? {
    val ids = (data["ItemIds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull() }
        ?.filter { it.isNotBlank() }.orEmpty()
    if (ids.isEmpty()) return null
    val mode = when (data.string("PlayCommand")?.lowercase()) {
        "playnext" -> PlayMode.NEXT
        "playlast" -> PlayMode.LAST
        "playshuffle" -> PlayMode.SHUFFLE
        else -> PlayMode.NOW // PlayNow, PlayInstantMix
    }
    return RemoteMessage.Play(
        itemIds = ids,
        mode = mode,
        startIndex = data.long("StartIndex")?.toInt()?.coerceAtLeast(0) ?: 0,
        startPositionMs = data.long("StartPositionTicks")?.let { it / 10_000 }?.takeIf { it > 0 },
    )
}

private fun parsePlaystate(data: JsonObject): RemoteMessage? {
    val command = when (data.string("Command")?.lowercase()) {
        "stop" -> PlaystateCommand.STOP
        "pause" -> PlaystateCommand.PAUSE
        "unpause" -> PlaystateCommand.UNPAUSE
        "playpause" -> PlaystateCommand.PLAY_PAUSE
        "nexttrack" -> PlaystateCommand.NEXT
        "previoustrack" -> PlaystateCommand.PREVIOUS
        "seek" -> PlaystateCommand.SEEK
        "rewind" -> PlaystateCommand.REWIND
        "fastforward" -> PlaystateCommand.FAST_FORWARD
        else -> return null
    }
    val seek = data.long("SeekPositionTicks")?.let { (it / 10_000).coerceAtLeast(0) }
    if (command == PlaystateCommand.SEEK && seek == null) return null
    return RemoteMessage.Playstate(command, seek)
}

private fun parseGeneralCommand(data: JsonObject): RemoteMessage? {
    val args = data["Arguments"] as? JsonObject ?: JsonObject(emptyMap())
    return when (data.string("Name")?.lowercase()) {
        "setvolume" -> args.long("Volume")?.let { RemoteMessage.SetVolume(it.toInt().coerceIn(0, 100)) }
        "volumeup" -> RemoteMessage.VolumeStep(up = true)
        "volumedown" -> RemoteMessage.VolumeStep(up = false)
        "mute" -> RemoteMessage.Mute(MuteMode.MUTE)
        "unmute" -> RemoteMessage.Mute(MuteMode.UNMUTE)
        "togglemute" -> RemoteMessage.Mute(MuteMode.TOGGLE)
        "displaymessage" -> {
            val header = args.string("Header")?.trim().orEmpty()
            val text = args.string("Text")?.trim().orEmpty()
            if (header.isEmpty() && text.isEmpty()) null
            else RemoteMessage.DisplayMessage(header, text, args.long("TimeoutMs"))
        }
        else -> null
    }
}

private fun JsonPrimitive.contentOrNull(): String? = if (this is JsonNull) null else content

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull()

/** Zahl, auch wenn sie als Text kommt (Argumente von GeneralCommand sind immer Text) */
private fun JsonObject.long(key: String): Long? {
    val s = string(key)?.trim() ?: return null
    return s.toLongOrNull() ?: s.toDoubleOrNull()?.toLong()
}

/**
 * Wo die Wiedergabe nach einem Abspiel-Befehl beginnt. Fehlen IDs (gelöscht, kein Audio),
 * rutscht der Rest nach vorn: dann über die ID suchen statt blind den Index zu nehmen.
 */
fun startIndexFor(requested: List<String>, startIndex: Int, resolved: List<String>): Int {
    if (resolved.isEmpty()) return 0
    val wanted = requested.getOrNull(startIndex)
    val idx = if (wanted != null) resolved.indexOf(wanted) else -1
    return if (idx >= 0) idx else startIndex.coerceIn(0, resolved.size - 1)
}

/**
 * Höchstens [max] IDs für einen Abspiel-Befehl, der angetippte Titel ist immer dabei.
 * Kurze Listen (ein Album) gehen ganz mit, dann geht auch "zurück" auf dem anderen Gerät.
 * Ergebnis: IDs und Startindex darin.
 */
fun playWindow(ids: List<String>, index: Int, max: Int = MAX_PLAY_IDS): Pair<List<String>, Int> {
    if (ids.isEmpty()) return ids to 0
    val i = index.coerceIn(0, ids.size - 1)
    if (ids.size <= max) return ids to i
    return ids.subList(i, min(ids.size, i + max)) to 0
}

/**
 * Position eines anderen Geräts jetzt: der Server rechnet beim Abfragen schon hoch,
 * dazwischen zählen wir selbst weiter.
 */
fun extrapolatePosition(positionMs: Long, durationMs: Long, paused: Boolean, elapsedMs: Long): Long {
    if (paused || elapsedMs <= 0) return positionMs
    val pos = positionMs + elapsedMs
    return if (durationMs > 0) min(pos, durationMs) else pos
}

/** Lautstärke 0..100 auf die Stufen von Android (0..[max]) und zurück, gerundet */
fun volumeToIndex(percent: Int, max: Int): Int = (percent.coerceIn(0, 100) * max + 50) / 100

fun indexToVolume(index: Int, max: Int): Int = if (max <= 0) 0 else (index.coerceIn(0, max) * 100 + max / 2) / max

/** Ein anderes Gerät, wie GET /Sessions es beschreibt */
data class RemoteSession(
    val id: String,
    val deviceId: String,
    val deviceName: String,
    val client: String,
    val userName: String,
    val supportedCommands: Set<String>,
    /** null = dort läuft nichts */
    val track: Track?,
    val positionMs: Long,
    val paused: Boolean,
    /** 0..100, null wenn das Gerät keine meldet */
    val volume: Int?,
    val muted: Boolean,
) {
    val canSetVolume: Boolean get() = "SetVolume" in supportedCommands
    val canMute: Boolean get() = "ToggleMute" in supportedCommands
    val canStepVolume: Boolean get() = "VolumeUp" in supportedCommands && "VolumeDown" in supportedCommands
}

/**
 * Eigene Befehle gelten kurz als Wahrheit, bis der Server sie bestätigt. Sonst springt die
 * Anzeige nach einem Tipp auf Pause noch einmal zurück: das andere Gerät meldet seinen neuen
 * Zustand erst nach einem Moment, die Abfrage dazwischen kennt noch den alten.
 */
class Holds(private val holdMs: Long = HOLD_MS) {
    private var paused: Boolean? = null
    private var pausedAt = 0L
    private var volume: Int? = null
    private var volumeBefore: Int? = null
    private var volumeAt = 0L
    private var muted: Boolean? = null
    private var mutedAt = 0L
    private var seekMs: Long? = null
    private var seekTrack: String? = null
    private var seekAt = 0L
    private var track: Track? = null
    private var trackStartMs = 0L
    private var trackAt = 0L

    fun paused(value: Boolean, now: Long) {
        paused = value; pausedAt = now
    }

    /** [before]: was der Server zuletzt sagte; jede andere Zahl von dort gilt als Antwort */
    fun volume(value: Int, before: Int?, now: Long) {
        volume = value; volumeBefore = before; volumeAt = now
    }

    fun muted(value: Boolean, now: Long) {
        muted = value; mutedAt = now
    }

    fun seek(trackId: String?, positionMs: Long, now: Long) {
        seekTrack = trackId; seekMs = positionMs; seekAt = now
    }

    /** Neuer Titel angefordert: läuft ab [startMs], nicht pausiert */
    fun track(value: Track, startMs: Long, now: Long) {
        track = value; trackStartMs = startMs; trackAt = now
        seekMs = null
        paused = null
    }

    fun clear() {
        paused = null; volume = null; muted = null; seekMs = null; track = null
    }

    fun merge(s: RemoteSession, now: Long): RemoteSession {
        var r = s
        track?.let { t ->
            if (now - trackAt > holdMs || s.track?.id == t.id) {
                track = null
            } else {
                r = r.copy(track = t, positionMs = trackStartMs + (now - trackAt), paused = false)
                return r
            }
        }
        paused?.let { p ->
            if (now - pausedAt > holdMs || s.paused == p) paused = null else r = r.copy(paused = p)
        }
        volume?.let { v ->
            if (now - volumeAt > holdMs || s.volume != volumeBefore) volume = null else r = r.copy(volume = v)
        }
        muted?.let { m ->
            if (now - mutedAt > holdMs || s.muted == m) muted = null else r = r.copy(muted = m)
        }
        seekMs?.let { pos ->
            val expected = extrapolatePosition(pos, r.track?.durationMs ?: 0, r.paused, now - seekAt)
            if (now - seekAt > holdMs || s.track?.id != seekTrack || kotlin.math.abs(s.positionMs - expected) < SEEK_TOLERANCE_MS) {
                seekMs = null
            } else {
                r = r.copy(positionMs = expected)
            }
        }
        return r
    }

    companion object {
        const val HOLD_MS = 4_000L
        const val SEEK_TOLERANCE_MS = 2_500L
    }
}
