package io.github.epiklal.jfclite.data

import android.os.Build
import io.github.epiklal.jfclite.BuildConfig
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

/**
 * Schlanker Jellyfin-Client: nur das, was der Player braucht. Alle Aufrufe
 * blockieren - immer aus Dispatchers.IO aufrufen.
 */
class JellyfinApi(baseHttp: OkHttpClient, private val deviceId: String) {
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
        val device = cleanHeader(Build.MODEL ?: "Android")
        var value = "MediaBrowser Client=\"$CLIENT_NAME\", Device=\"$device\", " +
            "DeviceId=\"$deviceId\", Version=\"${BuildConfig.VERSION_NAME}\""
        if (withToken != null) value += ", Token=\"$withToken\""
        return value
    }

    private fun cleanHeader(s: String) = s.replace(Regex("[^\\x20-\\x7e]"), "").replace("\"", "")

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

    private fun post(path: String, payload: JsonObject?, timeoutClient: OkHttpClient = http): String {
        val body = (payload?.toString() ?: "").toRequestBody(jsonType)
        return call(request(url(path)).post(body).build(), timeoutClient) { it.body?.string() ?: "" }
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

    fun reportPlaying(trackId: String, positionMs: Long, paused: Boolean, session: String) =
        report("", trackId, positionMs, session) { put("IsPaused", paused); put("CanSeek", true) }

    fun reportProgress(trackId: String, positionMs: Long, paused: Boolean, session: String, event: String) =
        report("/Progress", trackId, positionMs, session) {
            put("IsPaused", paused); put("CanSeek", true); put("EventName", event)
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

    companion object {
        const val CLIENT_NAME = "Jellyfin Client Lite"
    }
}
