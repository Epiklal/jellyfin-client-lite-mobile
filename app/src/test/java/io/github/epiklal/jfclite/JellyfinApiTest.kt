package io.github.epiklal.jfclite

import io.github.epiklal.jfclite.data.ApiError
import io.github.epiklal.jfclite.data.JellyfinApi
import io.github.epiklal.jfclite.data.headerValue
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Antworten kommen aus einem Interceptor, es geht nichts ins Netz. */
class JellyfinApiTest {
    private fun api(code: Int = 200, type: String = "application/json", body: (path: String) -> String): JellyfinApi =
        apiWithQuery(code, type) { url -> body(url.encodedPath) }

    private fun apiWithQuery(code: Int = 200, type: String = "application/json", body: (url: okhttp3.HttpUrl) -> String): JellyfinApi {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("x")
                .body(body(req.url).toResponseBody(type.toMediaType()))
                .build()
        }.build()
        return JellyfinApi(client, "test-device").apply {
            serverUrl = "http://192.168.1.10:8096"
            token = "t"
            userId = "u1"
        }
    }

    // Hotel-WLAN mit Anmeldeseite, Proxy-Fehlerseite: 200, aber HTML
    private val portal = "<html><body>Bitte zuerst anmelden</body></html>"

    @Test
    fun `html instead of json is a network problem, not a crash`() {
        val api = api(type = "text/html") { portal }
        assertThrows(IOException::class.java) { api.checkToken() }
        assertThrows(IOException::class.java) { api.countTracks() }
        assertThrows(IOException::class.java) { api.fetchAllTracks() }
        assertThrows(IOException::class.java) { api.lyrics("t0") }
    }

    @Test
    fun `html at setup still says it is not a jellyfin server`() {
        val api = api(type = "text/html") { portal }
        val e = assertThrows(ApiError::class.java) { api.serverInfo() }
        assertEquals(ApiError.Kind.NOT_JELLYFIN, e.kind)
    }

    @Test
    fun `valid answers still parse`() {
        val api = api { path ->
            when {
                path.endsWith("/Items") -> """{"Items":[{"Id":"a","Name":"Lied","AlbumArtist":"X"}],"TotalRecordCount":1}"""
                path == "/Users/Me" -> """{"Id":"u1","Name":"test"}"""
                else -> "{}"
            }
        }
        api.checkToken()
        assertEquals(1, api.countTracks())
        assertEquals("Lied", api.fetchAllTracks().single().title)
    }

    // --- Fernsteuerung -----------------------------------------------------

    // gekürzt aus GET /Sessions?ControllableByUserId=... (Jellyfin 12.4)
    private val sessionsJson = """[
      {"Id":"s-own","DeviceId":"test-device","DeviceName":"Pixel","Client":"Jellyfin Client Lite","SupportsRemoteControl":true},
      {"Id":"s-pc","DeviceId":"pc-1","DeviceName":"werkstatt","Client":"Jellyfin Client Lite","UserName":"ich",
       "SupportsRemoteControl":true,"PlayableMediaTypes":["Audio"],
       "SupportedCommands":["SetVolume","VolumeUp","VolumeDown","ToggleMute","PlayState","Play"],
       "NowPlayingItem":{"Id":"t9","Name":"Lied","Artists":["A1","A2"],"AlbumArtist":"Band","Album":"Platte",
         "AlbumId":"al","RunTimeTicks":2400000000,"ImageTags":{},"AlbumPrimaryImageTag":"x"},
       "PlayState":{"PositionTicks":615000000,"IsPaused":true,"IsMuted":false,"VolumeLevel":35,"CanSeek":true}},
      {"Id":"s-web","DeviceId":"web-1","DeviceName":"Firefox","Client":"Jellyfin Web","SupportsRemoteControl":true,
       "PlayableMediaTypes":["Audio","Video"],"SupportedCommands":null},
      {"Id":"s-tv","DeviceId":"tv-1","DeviceName":"Fernseher","Client":"Kodi","SupportsRemoteControl":true,"PlayableMediaTypes":["Video"]},
      {"Id":"s-dash","DeviceId":"dash","DeviceName":"Dashboard","Client":"Jellyfin Web","SupportsRemoteControl":false}
    ]"""

    @Test
    fun `sessions without this phone, without video-only and uncontrollable ones`() {
        val api = api { sessionsJson }
        val list = api.sessions()
        assertEquals(listOf("Firefox", "werkstatt"), list.map { it.deviceName })
        val pc = list.single { it.id == "s-pc" }
        assertEquals("t9", pc.track?.id)
        assertEquals("Lied", pc.track?.title)
        assertEquals("Band", pc.track?.artist)
        assertEquals("al", pc.track?.coverId)
        assertEquals(240_000L, pc.track?.durationMs)
        assertEquals(61_500, pc.positionMs)
        assertTrue(pc.paused)
        assertEquals(35, pc.volume)
        assertTrue(pc.canSetVolume)
        val web = list.single { it.id == "s-web" }
        assertNull(web.track)
        assertNull(web.volume)
        assertFalse(web.canSetVolume)
    }

    @Test
    fun `play ids keep their order, albums become their tracks`() {
        val api = apiWithQuery { url ->
            val ids = url.queryParameter("Ids")
            val parent = url.queryParameter("ParentId")
            when {
                // Server liefert in eigener Reihenfolge
                ids != null -> """{"Items":[
                    {"Id":"album","Name":"Platte","Type":"MusicAlbum","IsFolder":true},
                    {"Id":"t2","Name":"Zwei","Type":"Audio","AlbumArtist":"X"},
                    {"Id":"movie","Name":"Film","Type":"Movie","IsFolder":false},
                    {"Id":"t1","Name":"Eins","Type":"Audio","AlbumArtist":"X"}],"TotalRecordCount":4}"""
                parent == "album" -> {
                    assertEquals("ParentIndexNumber,IndexNumber,SortName", url.queryParameter("SortBy"))
                    """{"Items":[{"Id":"a1","Name":"A1","Type":"Audio"},{"Id":"a2","Name":"A2","Type":"Audio"}],"TotalRecordCount":2}"""
                }
                else -> error("unexpected ${url}")
            }
        }
        val tracks = api.tracksForIds(listOf("t1", "album", "gone", "movie", "t2"))
        assertEquals(listOf("t1", "a1", "a2", "t2"), tracks.map { it.id })
    }

    @Test
    fun `device name keeps umlauts encoded and cannot break the header`() {
        assertEquals("Pixel 8", headerValue("Pixel 8"))
        assertEquals("J%C3%B6rgs Handy", headerValue("Jörgs Handy"))
        assertEquals("a%22b%2Cc%3Dd%25e%2Bf", headerValue("a\"b,c=d%e+f"))
        assertEquals("x %F0%9F%8E%B5", headerValue("x \uD83C\uDFB5"))
        val header = JellyfinApi(OkHttpClient(), "dev", "Jörgs \"Handy\"").authHeader("tok")
        assertTrue(header, header.contains("Device=\"J%C3%B6rgs %22Handy%22\""))
        assertTrue(header.contains("DeviceId=\"dev\""))
    }

    @Test
    fun `total size asks in chunks and copes with unknown sizes`() {
        val asked = ArrayList<Int>()
        val api = apiWithQuery { url ->
            val ids = url.queryParameter("Ids")!!.split(",")
            asked += ids.size
            ids.joinToString(",", """{"Items":[{"Id":"x"},""", "]}") { """{"Id":"$it","MediaSources":[{"Size":5000000000}]}""" }
        }
        assertEquals(250 * 5_000_000_000L, api.totalSize(List(250) { "t$it" }))
        assertEquals(listOf(100, 100, 50), asked)
    }
}
