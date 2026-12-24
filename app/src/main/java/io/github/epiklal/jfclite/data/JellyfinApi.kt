package io.github.epiklal.jfclite.data

import android.os.Build
import io.github.epiklal.jfclite.BuildConfig
import io.github.epiklal.jfclite.remote.CAPABILITIES
import io.github.epiklal.jfclite.remote.RemoteSession
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

class HttpException(val code: Int, message: String) : IOException(message)

/**
 * Antwort ist kein JSON, das wir lesen können: Anmeldeseite eines Hotel-WLANs, Fehlerseite
 * eines Proxys. Für die App wie ein Netzwerkfehler (offline weiter), nicht wie ein Absturz.
 */
class BadResponseException(cause: Throwable) : IOException("unexpected answer from server", cause)

/** Anmeldung/Server-Fehler mit einer Meldung, die man so anzeigen kann. */
class ApiError(val kind: Kind) : Exception(kind.name) {
    enum class Kind { WRONG_PASSWORD, QUICK_CONNECT_DISABLED, TOKEN_EXPIRED, NOT_JELLYFIN }
}

data class LyricLine(val startMs: Long?, val text: String)

@Serializable
private data class ItemsPage(
    val Items: List<Item> = emptyList(),
    val TotalRecordCount: Int = 0,
)

@Serializable
private data class Item(
    val Id: String,
    val Name: String? = null,
    val Type: String? = null,
    val IsFolder: Boolean? = null,
    val AlbumArtist: String? = null,
    val Artists: List<String>? = null,
    val Album: String? = null,
    val AlbumId: String? = null,
    val RunTimeTicks: Long? = null,
    val IndexNumber: Int? = null,
    val ParentIndexNumber: Int? = null,
    val ImageTags: Map<String, String>? = null,
    val AlbumPrimaryImageTag: String? = null,
)

@Serializable
private data class SizePage(val Items: List<SizeItem> = emptyList())

@Serializable
private data class SizeItem(val MediaSources: List<MediaSource>? = null)

@Serializable
private data class MediaSource(val Size: Long? = null)

@Serializable
data class ServerInfo(val ServerName: String = "", val Version: String = "", val Id: String = "")

@Serializable
private data class AuthResult(val AccessToken: String, val User: User)

@Serializable
private data class User(val Id: String, val Name: String = "")

@Serializable
private data class QuickConnect(val Code: String = "", val Secret: String = "", val Authenticated: Boolean = false)

@Serializable
private data class Lyrics(val Lyrics: List<LyricDto> = emptyList())

@Serializable
private data class LyricDto(val Start: Long? = null, val Text: String? = null)

/** Eintrag aus GET /Sessions: ein anderes Gerät, das gerade mit dem Server verbunden ist */
@Serializable
private data class SessionDto(
    val Id: String = "",
    val DeviceId: String? = null,
    val DeviceName: String? = null,
    val Client: String? = null,
    val UserName: String? = null,
    val SupportsRemoteControl: Boolean? = null,
    val SupportedCommands: List<String>? = null,
    val PlayableMediaTypes: List<String>? = null,
    val NowPlayingItem: Item? = null,
    val PlayState: PlayStateDto? = null,
)

@Serializable
private data class PlayStateDto(
    val PositionTicks: Long? = null,
    val IsPaused: Boolean? = null,
    val IsMuted: Boolean? = null,
    val VolumeLevel: Int? = null,
)

/**
 * Schlanker Jellyfin-Client: nur das, was der Player braucht. Alle Aufrufe
 * blockieren - immer aus Dispatchers.IO aufrufen.
 */
class JellyfinApi(
    baseHttp: OkHttpClient,
    private val deviceId: String,
    /** Name in Geräte-Listen anderer Apps, damit man zwei Handys auseinanderhalten kann */
    private val deviceName: String = Build.MODEL ?: "Android",
) {
    @Volatile var serverUrl: String = ""
        set(value) { field = value.trim().trimEnd('/') }
    @Volatile var token: String? = null
    @Volatile var userId: String? = null

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val jsonType = "application/json".toMediaType()

    /** Kurze Zeitlimits für alles außer dem Laden der Bibliothek. */
    private val http = baseHttp.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** Erstes Laden einer großen Bibliothek oder über VPN kann dauern. */
    private val slowHttp = baseHttp.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    /**
     * Wert für den "Authorization"-Header. Neuere Server lehnen die alten
     * X-Emby-Header ab, daher Client-Infos und Token zusammen hier.
     */
    fun authHeader(withToken: String? = token): String {
        val device = headerValue(deviceName.take(40)).ifEmpty { "Android" }
        var value = "MediaBrowser Client=\"$CLIENT_NAME\", Device=\"$device\", " +
            "DeviceId=\"$deviceId\", Version=\"${BuildConfig.VERSION_NAME}\""
        if (withToken != null) value += ", Token=\"$withToken\""
        return value
    }

    /** Anmeldedaten übernehmen, ohne neu anzumelden (gespeicherter Token). */
    fun use(login: Login) {
        serverUrl = login.serverUrl
        token = login.token
        userId = login.userId
    }

    private fun url(path: String, vararg params: Pair<String, Any?>): HttpUrl {
        val b = (serverUrl + path).toHttpUrl().newBuilder()
        for ((k, v) in params) if (v != null) b.addQueryParameter(k, v.toString())
        return b.build()
    }

    private fun request(url: HttpUrl) = Request.Builder().url(url).header("Authorization", authHeader())

    private inline fun <T> call(req: Request, client: OkHttpClient = http, body: (Response) -> T): T =
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw HttpException(resp.code, "HTTP ${resp.code} for ${req.url.encodedPath}")
            body(resp)
        }

    private inline fun <reified T> get(url: HttpUrl, client: OkHttpClient = http): T =
        call(request(url).get().build(), client) { decode<T>(it.body!!.string()) }

    private inline fun <reified T> decode(text: String): T = try {
        json.decodeFromString<T>(text)
    } catch (e: SerializationException) {
        throw BadResponseException(e)
    }

    private fun post(path: String, payload: JsonObject?, timeoutClient: OkHttpClient = http): String =
        post(url(path), payload, timeoutClient)

    private fun post(url: HttpUrl, payload: JsonObject?, timeoutClient: OkHttpClient = http): String {
        val body = (payload?.toString() ?: "").toRequestBody(jsonType)
        return call(request(url).post(body).build(), timeoutClient) { it.body?.string() ?: "" }
    }

    // --- Anmeldung -------------------------------------------------------

    /** Name und Version des Servers (ohne Anmeldung) - zugleich Test, ob die Adresse stimmt. */
    fun serverInfo(): ServerInfo {
        val info = try {
            get<ServerInfo>(url("/System/Info/Public"))
        } catch (e: BadResponseException) {
            throw ApiError(ApiError.Kind.NOT_JELLYFIN)
        }
        if (info.Id.isEmpty()) throw ApiError(ApiError.Kind.NOT_JELLYFIN)
        return info
    }

    fun login(username: String, password: String): Login {
        val payload = buildJsonObject { put("Username", username); put("Pw", password) }
        val text = try {
            token = null
            post("/Users/AuthenticateByName", payload)
        } catch (e: HttpException) {
            if (e.code == 401) throw ApiError(ApiError.Kind.WRONG_PASSWORD)
            throw e
        }
        return useAuth(decode<AuthResult>(text))
    }

    /** (Code zum Eingeben in Jellyfin, Geheimnis) */
    fun quickConnectStart(): Pair<String, String> {
        token = null
        val qc = try {
            decode<QuickConnect>(post("/QuickConnect/Initiate", null))
        } catch (e: HttpException) {
            if (e.code in listOf(400, 401, 403)) throw ApiError(ApiError.Kind.QUICK_CONNECT_DISABLED)
            throw e
        }
        return qc.Code to qc.Secret
    }

    fun quickConnectAuthorized(secret: String): Boolean =
        get<QuickConnect>(url("/QuickConnect/Connect", "secret" to secret)).Authenticated

    fun quickConnectLogin(secret: String): Login {
        val payload = buildJsonObject { put("Secret", secret) }
        return useAuth(decode<AuthResult>(post("/Users/AuthenticateWithQuickConnect", payload)))
    }

    private fun useAuth(auth: AuthResult): Login {
        token = auth.AccessToken
        userId = auth.User.Id
        return Login(serverUrl, auth.User.Id, auth.AccessToken, auth.User.Name)
    }

    /** Prüft den gespeicherten Token. */
    fun checkToken() {
        try {
            get<User>(url("/Users/Me"))
        } catch (e: HttpException) {
            if (e.code == 401) throw ApiError(ApiError.Kind.TOKEN_EXPIRED)
            throw e
        }
    }

    /** Meldet den Token beim Server ab. */
    fun logout() {
        try {
            post("/Sessions/Logout", null)
        } catch (_: IOException) {
        }
        token = null
    }

    // --- Bibliothek ------------------------------------------------------

    /** Holt ALLE Audio-Titel in Seiten zu 500 (schonend für den Server). */
    fun fetchAllTracks(onProgress: (loaded: Int, total: Int) -> Unit = { _, _ -> }): List<Track> {
        val user = userId ?: error("not logged in")
        val tracks = ArrayList<Track>()
        var start = 0
        val pageSize = 500
        while (true) {
            val page = get<ItemsPage>(
                url(
                    "/Users/$user/Items",
                    "IncludeItemTypes" to "Audio",
                    "Recursive" to "true",
                    "Fields" to "RunTimeTicks",
                    "EnableImages" to "true",
                    "EnableImageTypes" to "Primary",
                    "ImageTypeLimit" to 1,
                    "EnableUserData" to "false",
                    "StartIndex" to start,
                    "Limit" to pageSize,
                ),
                slowHttp,
            )
            for (item in page.Items) tracks += item.toTrack()
            start += pageSize
            onProgress(tracks.size, page.TotalRecordCount)
            if (start >= page.TotalRecordCount || page.Items.isEmpty()) break
        }
        return dropForeignAlbumCovers(tracks)
    }

    private fun Item.toTrack(): Track {
        val cover = when {
            ImageTags?.get("Primary") != null -> Id
            AlbumPrimaryImageTag != null -> AlbumId ?: ""
            else -> ""
        }
        return Track(
            id = Id,
            title = cleanTag(Name).ifEmpty { "?" },
            artist = cleanTag(AlbumArtist?.takeIf { it.isNotBlank() } ?: Artists?.firstOrNull()).ifEmpty { "?" },
            album = cleanTag(Album),
            durationTicks = RunTimeTicks ?: 0,
            albumId = AlbumId ?: "",
            trackNo = (ParentIndexNumber ?: 0) * 1000 + (IndexNumber ?: 0),
            coverId = cover,
        )
    }

    fun countTracks(vararg filters: Pair<String, String>): Int {
        val user = userId ?: error("not logged in")
        return get<ItemsPage>(
            url(
                "/Users/$user/Items",
                "IncludeItemTypes" to "Audio",
                "Recursive" to "true",
                "Limit" to 0,
                "EnableImages" to "false",
                "EnableUserData" to "false",
                *filters,
            ),
        ).TotalRecordCount
    }

    /** Größe der Originaldateien zusammen, in Bytes. [onPage] läuft nach jeder Abfrage und darf abbrechen. */
    fun totalSize(ids: List<String>, onPage: () -> Unit = {}): Long {
        val user = userId ?: error("not logged in")
        return ids.chunked(100).sumOf { chunk ->
            onPage()
            get<SizePage>(
                url(
                    "/Users/$user/Items",
                    "Ids" to chunk.joinToString(","),
                    "Fields" to "MediaSources",
                    "EnableImages" to "false",
                    "EnableUserData" to "false",
                ),
                slowHttp,
            ).Items.sumOf { it.MediaSources?.firstOrNull()?.Size ?: 0L }
        }
    }

    /**
     * Titel zu den IDs eines Abspiel-Befehls von einem anderen Gerät, in derselben Reihenfolge.
     * Jellyfin Web schickt beim Abspielen eines Albums, einer Playlist oder eines Interpreten
     * dessen ID statt der Titel: die werden hier zu ihren Titeln.
     */
    fun tracksForIds(ids: List<String>): List<Track> {
        val user = userId ?: error("not logged in")
        val items = HashMap<String, Item>()
        for (chunk in ids.distinct().chunked(100)) {
            val page = get<ItemsPage>(
                url(
                    "/Users/$user/Items",
                    "Ids" to chunk.joinToString(","),
                    "Fields" to "RunTimeTicks",
                    "EnableImageTypes" to "Primary",
                    "ImageTypeLimit" to 1,
                    "EnableUserData" to "false",
                ),
            )
            for (item in page.Items) items[item.Id] = item
        }
        val tracks = ArrayList<Track>()
        for (id in ids) {
            val item = items[id] ?: continue
            when {
                item.Type == "Audio" -> tracks += item.toTrack()
                item.IsFolder == true || item.Type == "MusicArtist" || item.Type == "MusicGenre" -> tracks += childTracks(item)
            }
        }
        return tracks
    }

    private fun childTracks(item: Item): List<Track> {
        val user = userId ?: error("not logged in")
        val filter = when (item.Type) {
            "MusicArtist" -> "ArtistIds" to item.Id
            "MusicGenre" -> "GenreIds" to item.Id
            else -> "ParentId" to item.Id
        }
        val sort = when (item.Type) {
            "Playlist" -> null // Reihenfolge der Playlist behalten
            "MusicAlbum" -> "ParentIndexNumber,IndexNumber,SortName"
            else -> "AlbumArtist,Album,ParentIndexNumber,IndexNumber,SortName"
        }
        return get<ItemsPage>(
            url(
                "/Users/$user/Items",
                filter,
                "IncludeItemTypes" to "Audio",
                "Recursive" to "true",
                "SortBy" to sort,
                "Fields" to "RunTimeTicks",
                "EnableImageTypes" to "Primary",
                "ImageTypeLimit" to 1,
                "EnableUserData" to "false",
                "Limit" to MAX_EXPANDED_TRACKS,
            ),
        ).Items.map { it.toTrack() }
    }

    fun lyrics(trackId: String): List<LyricLine> {
        return try {
            get<Lyrics>(url("/Audio/$trackId/Lyrics")).Lyrics.take(1000).map {
                LyricLine(it.Start?.let { s -> s / 10_000 }, cleanTag(it.Text))
            }
        } catch (e: HttpException) {
            if (e.code == 404 || e.code == 400) emptyList() else throw e
        }
    }

    // --- Adressen --------------------------------------------------------

    /** Direkter, nicht transcodierter Stream. Der Token geht als Header mit, nicht in der Adresse. */
    fun streamUrl(trackId: String) = "$serverUrl/Audio/$trackId/stream?static=true"

    fun coverUrl(itemId: String, size: Int) =
        "$serverUrl/Items/$itemId/Images/Primary?maxWidth=$size&maxHeight=$size&quality=85"

    // --- Wiedergabe melden ----------------------------------------------

    fun reportPlaying(trackId: String, positionMs: Long, paused: Boolean, volume: Int, muted: Boolean, session: String) =
        report("", trackId, positionMs, session) {
            put("IsPaused", paused); put("CanSeek", true); put("VolumeLevel", volume); put("IsMuted", muted)
        }

    fun reportProgress(
        trackId: String, positionMs: Long, paused: Boolean, volume: Int, muted: Boolean, session: String, event: String,
    ) = report("/Progress", trackId, positionMs, session) {
        put("IsPaused", paused); put("CanSeek", true); put("VolumeLevel", volume); put("IsMuted", muted)
        put("EventName", event)
    }

    fun reportStopped(trackId: String, positionMs: Long, session: String) =
        report("/Stopped", trackId, positionMs, session) {}

    private fun report(
        path: String, trackId: String, positionMs: Long, session: String,
        extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ) {
        val payload = buildJsonObject {
            put("ItemId", trackId)
            put("MediaSourceId", trackId)
            put("PositionTicks", positionMs.coerceAtLeast(0) * 10_000)
            put("PlayMethod", "DirectPlay")
            put("PlaySessionId", session)
            extra()
        }
        post("/Sessions/Playing$path", payload)
    }

    // --- Fernsteuerung ---------------------------------------------------

    /** Adresse des WebSockets, über den der Server Befehle anderer Geräte schickt (OkHttp nimmt http/https). */
    fun socketUrl(): HttpUrl = url("/socket", "deviceId" to deviceId)

    /** Erst damit erscheint das Handy in den Geräte-Listen anderer Apps (bei offenem WebSocket). */
    fun postCapabilities() {
        post("/Sessions/Capabilities/Full", CAPABILITIES)
    }

    /** Andere Geräte, die dieser Benutzer steuern darf, ohne dieses Handy. */
    fun sessions(): List<RemoteSession> {
        val user = userId ?: error("not logged in")
        return get<List<SessionDto>>(url("/Sessions", "ControllableByUserId" to user))
            .filter { s ->
                s.SupportsRemoteControl == true && s.DeviceId != deviceId && s.Id.isNotEmpty() &&
                    (s.PlayableMediaTypes.isNullOrEmpty() || s.PlayableMediaTypes.any { it.equals("Audio", true) })
            }
            .map { s ->
                val state = s.PlayState
                RemoteSession(
                    id = s.Id,
                    deviceId = s.DeviceId ?: "",
                    deviceName = cleanTag(s.DeviceName).ifEmpty { cleanTag(s.Client) },
                    client = cleanTag(s.Client),
                    userName = cleanTag(s.UserName),
                    supportedCommands = s.SupportedCommands.orEmpty().toSet(),
                    track = s.NowPlayingItem?.toTrack(),
                    positionMs = (state?.PositionTicks ?: 0) / 10_000,
                    paused = state?.IsPaused ?: false,
                    volume = state?.VolumeLevel,
                    muted = state?.IsMuted ?: false,
                )
            }
            .sortedBy { it.deviceName.lowercase() }
    }

    /** Titel auf einem anderen Gerät abspielen; [command] PlayNow, PlayNext oder PlayLast */
    fun sendPlay(sessionId: String, ids: List<String>, startIndex: Int, startPositionMs: Long? = null, command: String = "PlayNow") {
        post(
            url(
                "/Sessions/$sessionId/Playing",
                "playCommand" to command,
                "itemIds" to ids.joinToString(","),
                "startIndex" to startIndex,
                "startPositionTicks" to startPositionMs?.let { it * 10_000 },
            ),
            null,
        )
    }

    /** Pause, Unpause, PlayPause, NextTrack, PreviousTrack, Stop */
    fun sendPlaystate(sessionId: String, command: String) {
        post(url("/Sessions/$sessionId/Playing/$command"), null)
    }

    fun sendSeek(sessionId: String, positionMs: Long) {
        post(url("/Sessions/$sessionId/Playing/Seek", "seekPositionTicks" to positionMs.coerceAtLeast(0) * 10_000), null)
    }

    /** z.B. SetVolume mit Volume = "55" (Jellyfin will die Werte als Text) */
    fun sendCommand(sessionId: String, name: String, arguments: Map<String, String> = emptyMap()) {
        val payload = buildJsonObject {
            put("Name", name)
            putJsonObject("Arguments") { for ((k, v) in arguments) put(k, v) }
        }
        post("/Sessions/$sessionId/Command", payload)
    }

    companion object {
        const val CLIENT_NAME = "Jellyfin Client Lite"

        /** Mehr Titel holt ein Abspiel-Befehl für ein Album, eine Playlist oder einen Ordner nicht */
        const val MAX_EXPANDED_TRACKS = 1000
    }
}

/**
 * Wert für den Authorization-Header. Jellyfin dekodiert %-Folgen darin (geprüft mit 12.4),
 * so bleiben Umlaute im Gerätenamen erhalten. Normaler Text bleibt, wie er ist; kodiert wird
 * nur, was den Header zerbrechen würde oder sonst falsch dekodiert ankäme.
 */
fun headerValue(s: String): String {
    val out = StringBuilder()
    cleanTag(s).codePoints().forEach { cp ->
        when {
            cp in 0x20..0x7e && cp.toChar() !in "\",=%+" -> out.appendCodePoint(cp)
            Character.isISOControl(cp) -> {}
            else -> for (b in String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)) {
                out.append("%%%02X".format(b.toInt() and 0xff))
            }
        }
    }
    return out.toString()
}
