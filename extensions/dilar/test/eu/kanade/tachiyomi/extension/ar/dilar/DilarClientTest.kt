package eu.kanade.tachiyomi.extension.ar.dilar

import okhttp3.Headers
import org.json.JSONObject
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DilarClientTest {
    private val now = 1_700_000_000_000L
    private val readerUrl = "https://dilar.tube/reader/471/Title/63?release=20176"

    private val fixedKeyPair: KeyPair by lazy {
        val factory = KeyFactory.getInstance("EC")
        val private = factory.generatePrivate(
            PKCS8EncodedKeySpec(java.util.Base64.getDecoder().decode(CLIENT_PRIVATE_PKCS8)),
        )
        val public = factory.generatePublic(
            X509EncodedKeySpec(java.util.Base64.getDecoder().decode(CLIENT_PUBLIC_X509)),
        )
        KeyPair(public, private)
    }

    private fun client(fake: DilarApi, clock: () -> Long = { now }) =
        DilarClient(fake, "https://dilar.tube", clock, fixedKeyPair)

    @Test
    fun `opens a free-pass chapter and decrypts assets`() {
        val fake = FakeDilarApi()
        fake.enqueue("GET", "/api/chapters/20176", lockedJson())
        fake.enqueue("POST", "/api/chapters/20176/unlock/free", unlockJson())
        fake.enqueue("GET", "/api/chapters/20176", unlockedJson("test-media-token"))

        val chapter = client(fake).openChapter("20176", readerUrl)

        assertEquals(2, chapter.pages.size)
        assertEquals("233/168-test", chapter.storageKey)
        assertEquals("test-media-token", chapter.mediaToken)
        assertEquals(listOf("GET", "POST", "GET"), fake.calls.map { it.method })
        assertEquals("test-pass-token", fake.calls[2].headers["X-Unlock-Free-Chapter"])
    }

    @Test
    fun `uses top-level pages without unlocking`() {
        val fake = FakeDilarApi()
        fake.enqueue(
            "GET",
            "/api/chapters/20176",
            JSONObject(
                """{"free_pass_required":false,"media_token":"m1","media_token_expires_in":600,"storage_key":"233/top","pages":[{"url":"1.webp","order":0}]}""",
            ),
        )

        val chapter = client(fake).openChapter("20176", readerUrl)

        assertEquals(1, chapter.pages.size)
        assertEquals(1, fake.calls.size)
    }

    @Test
    fun `unlocks once when assets are present without a pass flag`() {
        val fake = FakeDilarApi()
        fake.enqueue(
            "GET",
            "/api/chapters/20176",
            JSONObject(
                """{"free_pass_required":false,"media_token":"test-media-token","media_token_expires_in":600,"assets_enc":$ASSETS_ENC}""",
            ),
        )
        fake.enqueue("POST", "/api/chapters/20176/unlock/free", unlockJson())
        fake.enqueue("GET", "/api/chapters/20176", unlockedJson("test-media-token"))

        val chapter = client(fake).openChapter("20176", readerUrl)

        assertEquals(2, chapter.pages.size)
        assertEquals(listOf("GET", "POST", "GET"), fake.calls.map { it.method })
    }

    @Test
    fun `falls back to an empty pass token when unlock is refused`() {
        val fake = FakeDilarApi()
        fake.enqueue(
            "GET",
            "/api/chapters/20176",
            JSONObject(
                """{"free_pass_required":false,"media_token":"test-media-token","media_token_expires_in":600,"assets_enc":$EMPTY_ASSETS_ENC}""",
            ),
        )
        fake.fail("POST", "/api/chapters/20176/unlock/free", DilarApiException(403, """{"code":"GRANT_DISABLED"}"""))

        val chapter = client(fake).openChapter("20176", readerUrl)

        assertEquals("233/empty", chapter.storageKey)
    }

    @Test
    fun `cold cache refetches chapter and builds image url`() {
        val fake = FakeDilarApi()
        fake.enqueue("GET", "/api/chapters/20176", lockedJson())
        fake.enqueue("POST", "/api/chapters/20176/unlock/free", unlockJson())
        fake.enqueue("GET", "/api/chapters/20176", unlockedJson("test-media-token"))

        val url = client(fake).freshImageUrl(readerUrl, "1.webp")

        assertEquals(
            "https://dilar.tube/uploads/releases/233/168-test/hq/1.webp?t=test-media-token",
            url,
        )
    }

    @Test
    fun `accepts a full image url from an older page cache`() {
        val fake = FakeDilarApi()
        fake.enqueue("GET", "/api/chapters/20176", lockedJson())
        fake.enqueue("POST", "/api/chapters/20176/unlock/free", unlockJson())
        fake.enqueue("GET", "/api/chapters/20176", unlockedJson("test-media-token"))

        val url = client(fake).freshImageUrl(
            readerUrl,
            "https://dilar.tube/uploads/releases/old/old-key/hq/1.webp",
        )

        assertEquals(
            "https://dilar.tube/uploads/releases/233/168-test/hq/1.webp?t=test-media-token",
            url,
        )
    }

    @Test
    fun `refreshes media token within sixty seconds of expiry`() {
        var clock = now
        val fake = FakeDilarApi()
        fake.enqueue("GET", "/api/chapters/20176", lockedJson(ttl = 120))
        fake.enqueue("POST", "/api/chapters/20176/unlock/free", unlockJson())
        fake.enqueue("GET", "/api/chapters/20176", unlockedTopLevelJson("m1", ttl = 120))
        val client = client(fake) { clock }

        assertEquals("m1", client.openChapter("20176", readerUrl).mediaToken)
        clock += 61_000

        fake.enqueue("GET", "/api/chapters/20176", lockedJson(ttl = 120))
        fake.enqueue("GET", "/api/chapters/20176", unlockedTopLevelJson("m2", ttl = 120))
        val url = client.freshImageUrl(readerUrl, "1.webp")

        assertEquals("test-pass-token", fake.calls[3].headers["X-Unlock-Free-Chapter"])
        assertTrue(url.endsWith("?t=m2"))
    }

    @Test
    fun `api headers include a p256 public key`() {
        val headers = client(FakeDilarApi()).apiHeaders()
        assertEquals("desktop", headers["X-Client-Form"])
        val raw = DilarCrypto.b64UrlDecode(headers["X-DH-Pub"]!!)
        assertEquals(65, raw.size)
        assertEquals(0x04.toByte(), raw[0])
    }

    @Test
    fun `decrypts an envelope response before returning it`() {
        val fake = FakeDilarApi()
        fake.enqueue("GET", "/api/ping", JSONObject(V17_ENVELOPE))

        val json = client(fake).getJson("/api/ping")

        assertEquals(true, json.getBoolean("ok"))
        assertEquals("scheme17", json.getString("kind"))
    }

    @Test
    fun `image headers use image accept and reader referer`() {
        val headers = client(FakeDilarApi()).imageHeaders(readerUrl)
        assertTrue(headers["Accept"]!!.startsWith("image/"))
        assertEquals(readerUrl, headers["Referer"])
        assertEquals(null, headers["X-DH-Pub"])
    }

    @Test
    fun `maps rate limiting to arabic`() {
        val fake = FakeDilarApi()
        fake.fail("GET", "/api/chapters/20176", DilarApiException(429, """{"code":"RATE_LIMITED"}"""))
        val error = assertFailsWith<DilarException> {
            client(fake).openChapter("20176", readerUrl)
        }
        assertEquals("تم تجاوز الحد. انتظر قليلًا ثم أعد المحاولة.", error.message)
    }

    @Test
    fun `maps a missing chapter to arabic`() {
        val fake = FakeDilarApi()
        fake.fail("GET", "/api/chapters/20176", DilarApiException(404, """{"code":"NOT_FOUND"}"""))
        val error = assertFailsWith<DilarException> {
            client(fake).openChapter("20176", readerUrl)
        }
        assertEquals("الفصل غير متوفر.", error.message)
    }

    @Test
    fun `maps an app-only chapter to arabic under a turkish locale`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"))
            val fake = FakeDilarApi()
            fake.fail("GET", "/api/chapters/20176", DilarApiException(403, """{"code":"APP_EXCLUSIVE"}"""))
            val error = assertFailsWith<DilarException> {
                client(fake).openChapter("20176", readerUrl)
            }
            assertEquals("هذا الفصل متاح في تطبيق Dilar فقط.", error.message)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `maps an html block page to a network error`() {
        val fake = FakeDilarApi()
        fake.fail("GET", "/api/chapters/20176", DilarApiException(403, "<html>blocked</html>"))
        val error = assertFailsWith<DilarException> {
            client(fake).openChapter("20176", readerUrl)
        }
        assertEquals("تعذر الاتصال بالموقع. أعد المحاولة.", error.message)
    }

    @Test
    fun `mark viewed posts asynchronously`() {
        val fake = FakeDilarApi()
        client(fake).markViewed("20176")
        assertEquals("POST_ASYNC", fake.calls.single().method)
        assertEquals("/api/chapters/20176/view", fake.calls.single().path)
        assertEquals("{}", fake.calls.single().body)
    }

    private fun lockedJson(ttl: Long = 600) = JSONObject(
        """{"free_pass_required":true,"media_token":"locked","media_token_expires_in":$ttl}""",
    )

    private fun unlockJson() = JSONObject(
        """{"token":"test-pass-token","expires_at":${now + 1_800_000},"ttl_seconds":1800}""",
    )

    private fun unlockedJson(mediaToken: String, ttl: Long = 600) = JSONObject(
        """{"series_id":"471","media_token":"$mediaToken","media_token_expires_in":$ttl,"assets_enc":$ASSETS_ENC}""",
    )

    private fun unlockedTopLevelJson(mediaToken: String, ttl: Long = 600) = JSONObject(
        """{"series_id":"471","media_token":"$mediaToken","media_token_expires_in":$ttl,"storage_key":"233/168-test","pages":[{"url":"1.webp","order":0}]}""",
    )

    private companion object {
        const val CLIENT_PRIVATE_PKCS8 =
            "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgAQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyChRANCAARRXD1uueOWuQTT/sp/VP3NDMHpl783XcpRWtCmw7QDX0U2vjpQ8xj7+aVHWQKiIVAr7w1X4IxTsswKVvF9n5NU"
        const val CLIENT_PUBLIC_X509 =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEUVw9brnjlrkE0/7Kf1T9zQzB6Ze/N13KUVrQpsO0A19FNr46UPMY+/mlR1kCoiFQK+8NV+CMU7LMClbxfZ+TVA=="
        const val V17_ENVELOPE =
            """{"v":17,"e":1,"epk":"BB8UAUa_sbJR-E9N2-DUzc_Xev2YSpUg41eUAh-DErue7JlaCLH6dwTfPcwLUKlmUmP7dxH5X5-KRJxQluR8iSs","iv":"CgsMDQ4PEBESExQV","ct":"FGe9s3-6f9os08A3_f94DmqbG5_mi2JJqav_9M4YKwfiieWT8aKyve7u97FBRKBTaGioEvzX_rFH","tag":"KJYJ3W3BnBiAk9CSfbRzPg"}"""
        const val ASSETS_ENC =
            """{"v":1,"k":"f1","e":1,"s":"KCkqKywtLi8wMTIzNDU2Nw","iv":"PD0-P0BBQkNERUZH","ct":"p1lpWhJhWdKi1LIPRIHtJ_aSZsFixJky-DYK5SSHfwEX7Qn8iHcnfK0yAqUapkYKUVRvSvUGqRuk7D50gMyopifQhesP4pReeI5WFpA750uSPbXuHc3zRgPfyrma-l1contiipM5LfBSrSKb_gJIZEP-alFZyENUt6Op7Ckf6zjRB_j-HEjEfkAZrRxxhPgKUdIz56D8452biPG_aWmaGKsXnA","tag":"vCB9z4T-JFQKGyPoYxzLhg"}"""
        const val EMPTY_ASSETS_ENC =
            """{"v":1,"k":"f1","e":1,"s":"KCkqKywtLi8wMTIzNDU2Nw","iv":"PD0-P0BBQkNERUZH","ct":"MMRQsiquCdoQFzBD845B9QuIoSff-ZdQDoE1kjoz935rH8qT9yl0lhA4wjv065K8hsGzmKTiHTIu4CnL4LeQ4CVG2yGX_MYNIjex6zMnxok","tag":"3XMMm0PzqMuDSkE0kiagYQ"}"""
    }
}

private class FakeDilarApi : DilarApi {
    data class Call(val method: String, val path: String, val headers: Headers, val body: String?)

    val calls = mutableListOf<Call>()
    private val responses = mutableMapOf<String, ArrayDeque<JSONObject>>()
    private val failures = mutableMapOf<String, DilarApiException>()

    fun enqueue(method: String, path: String, json: JSONObject) {
        responses.getOrPut("$method $path") { ArrayDeque() }.addLast(json)
    }

    fun fail(method: String, path: String, error: DilarApiException) {
        failures["$method $path"] = error
    }

    override fun get(path: String, headers: Headers): JSONObject =
        next("GET", path, headers, null)

    override fun post(path: String, body: JSONObject, headers: Headers): JSONObject =
        next("POST", path, headers, body.toString())

    override fun postAsync(path: String, body: JSONObject, headers: Headers) {
        calls += Call("POST_ASYNC", path, headers, body.toString())
    }

    private fun next(method: String, path: String, headers: Headers, body: String?): JSONObject {
        calls += Call(method, path, headers, body)
        failures["$method $path"]?.let { throw it }
        return responses["$method $path"]?.removeFirstOrNull()
            ?: throw DilarApiException(404, """{"code":"NOT_FOUND"}""")
    }
}
