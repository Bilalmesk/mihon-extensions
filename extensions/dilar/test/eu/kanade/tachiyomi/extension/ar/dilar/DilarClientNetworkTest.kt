package eu.kanade.tachiyomi.extension.ar.dilar

import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Focused coverage for the transport-failure half of the spec's error table:
 * genuine network failures and invalid-JSON success bodies must map to the
 * Arabic network message instead of leaking `IOException`/`JSONException`.
 */
class DilarClientNetworkTest {
    private val now = 1_700_000_000_000L
    private val baseUrl = "https://dilar.tube"
    private val readerUrl = "https://dilar.tube/reader/471/Title/63?release=20176"

    private class OfflineApi : DilarApi {
        override fun get(path: String, headers: Headers): JSONObject =
            throw IOException("offline")

        override fun post(path: String, body: JSONObject, headers: Headers): JSONObject =
            throw IOException("offline")

        override fun postAsync(path: String, body: JSONObject, headers: Headers): Unit =
            throw IOException("offline")
    }

    @Test
    fun `maps a transport io failure on get to arabic`() {
        val client = DilarClient(OfflineApi(), baseUrl, { now })

        val error = assertFailsWith<DilarException> {
            client.getJson("/api/ping")
        }

        assertEquals("تعذر الاتصال بالموقع. أعد المحاولة.", error.message)
    }

    @Test
    fun `maps a transport io failure while opening a chapter to arabic`() {
        val client = DilarClient(OfflineApi(), baseUrl, { now })

        val error = assertFailsWith<DilarException> {
            client.openChapter("20176", readerUrl)
        }

        assertEquals("تعذر الاتصال بالموقع. أعد المحاولة.", error.message)
    }

    @Test
    fun `maps an invalid json success body to arabic`() {
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_2)
                    .code(200)
                    .message("OK")
                    .body("<html>blocked</html>".toResponseBody("text/html; charset=utf-8".toMediaType()))
                    .build()
            }
            .build()
        val client = DilarClient(OkHttpDilarApi(http, baseUrl), baseUrl, { now })

        val error = assertFailsWith<DilarException> {
            client.getJson("/api/ping")
        }

        assertEquals("تعذر الاتصال بالموقع. أعد المحاولة.", error.message)
    }
}
