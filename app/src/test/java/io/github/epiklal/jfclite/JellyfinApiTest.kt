package io.github.epiklal.jfclite

import io.github.epiklal.jfclite.data.ApiError
import io.github.epiklal.jfclite.data.JellyfinApi
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

/** Antworten kommen aus einem Interceptor, es geht nichts ins Netz. */
class JellyfinApiTest {
    private fun api(code: Int = 200, type: String = "application/json", body: (path: String) -> String): JellyfinApi {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("x")
                .body(body(req.url.encodedPath).toResponseBody(type.toMediaType()))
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
}
