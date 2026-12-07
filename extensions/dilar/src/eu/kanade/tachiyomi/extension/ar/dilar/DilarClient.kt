package eu.kanade.tachiyomi.extension.ar.dilar

import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.security.KeyPair
import java.util.Locale

/**
 * Raw transport used by [DilarClient]. Implementations return the decoded JSON
 * object for a 2xx response and throw [DilarApiException] otherwise.
 */
internal interface DilarApi {
    fun get(path: String, headers: Headers): JSONObject

    fun post(path: String, body: JSONObject, headers: Headers): JSONObject

    fun postAsync(path: String, body: JSONObject, headers: Headers)
}

internal class DilarApiException(val code: Int, val body: String) : Exception("HTTP $code")

/**
 * OkHttp-backed [DilarApi]. The client is supplied by the source so it shares
 * Mihon's connection pool, cookies and TLS settings.
 */
internal class OkHttpDilarApi(
    private val client: OkHttpClient,
    private val baseUrl: String,
) : DilarApi {

    override fun get(path: String, headers: Headers): JSONObject =
        execute(Request.Builder().url(url(path)).headers(headers).get().build())

    override fun post(path: String, body: JSONObject, headers: Headers): JSONObject =
        execute(
            Request.Builder()
                .url(url(path))
                .headers(headers)
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build(),
        )

    override fun postAsync(path: String, body: JSONObject, headers: Headers) {
        val request = Request.Builder()
            .url(url(path))
            .headers(headers)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(request).enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // Fire-and-forget: view tracking must never surface an error.
                }

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            },
        )
    }

    private fun execute(request: Request): JSONObject {
        client.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) throw DilarApiException(response.code, text)
            // A 2xx HTML block page is not JSON; carry the body so the client's
            // error mapping turns it into the Arabic network message.
            return try {
                JSONObject(text)
            } catch (error: JSONException) {
                throw DilarApiException(response.code, text)
            }
        }
    }

    private fun url(path: String): String =
        if (path.startsWith("http")) path else baseUrl.trimEnd('/') + path

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * A decrypted chapter plus the short-lived tokens needed to load its images.
 *
 * `storageKey` and `pages` come from the decrypted `assets_enc` payload because
 * the chapter response's own `storage_key` is null after unlock.
 */
internal data class CachedChapter(
    val releaseId: String,
    val seriesId: String,
    val readerUrl: String,
    val storageKey: String,
    val pages: List<DilarPage>,
    val mediaToken: String,
    val mediaTokenExpiresAt: Long,
    val passToken: String,
    val passExpiresAt: Long,
    val fetchedAt: Long,
)

/**
 * Native Dilar API client: request identity, envelope decryption, the chapter
 * unlock/refresh flow, an in-memory token cache and image URL building.
 *
 * Every public method is blocking; the source calls them on `Dispatchers.IO`.
 */
internal class DilarClient(
    private val api: DilarApi,
    private val baseUrl: String,
    private val now: () -> Long = System::currentTimeMillis,
    private val keyPair: KeyPair = DilarCrypto.generateKeyPair(),
) {

    private class PassToken(val token: String, val expiresAt: Long)

    private val lock = Any()
    private val cache = LinkedHashMap<String, CachedChapter>()
    private val parser = DilarParser()

    private val clientPublicKey: String by lazy {
        DilarCrypto.b64UrlEncode(DilarCrypto.publicKeyRaw(keyPair))
    }

    // ============================== Headers ==============================

    fun apiHeaders(): Headers = Headers.Builder()
        .add("User-Agent", USER_AGENT)
        .add("Accept", "application/json, text/plain, */*")
        .add("Accept-Language", LANGUAGE)
        .add("Referer", "$baseUrl/")
        .add("X-Requested-With", "XMLHttpRequest")
        .add("X-Client-Form", "desktop")
        .add("X-Crypto-Caps", "1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17")
        .add("X-DH-Pub", clientPublicKey)
        .build()

    fun imageHeaders(referer: String): Headers = Headers.Builder()
        .add("User-Agent", USER_AGENT)
        .add("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
        .add("Accept-Language", LANGUAGE)
        .add("Cache-Control", "no-cache")
        .add("Pragma", "no-cache")
        .add("Priority", "u=1, i")
        .add("Referer", referer)
        .add("Sec-Ch-Ua", "\"Chromium\";v=\"158\", \"Not.A/Brand\";v=\"24\", \"Brave\";v=\"158\"")
        .add("Sec-Ch-Ua-Mobile", "?0")
        .add("Sec-Ch-Ua-Platform", "\"Windows\"")
        .add("Sec-Fetch-Dest", "empty")
        .add("Sec-Fetch-Mode", "cors")
        .add("Sec-Fetch-Site", "same-origin")
        .build()

    // ============================== API entry points ==============================

    fun getJson(path: String): JSONObject = requestJson("GET", path, null, Headers.headersOf())

    fun postJson(
        path: String,
        body: JSONObject,
        extraHeaders: Headers = Headers.headersOf(),
    ): JSONObject = requestJson("POST", path, body, extraHeaders)

    private fun requestJson(
        method: String,
        path: String,
        body: JSONObject?,
        extraHeaders: Headers,
    ): JSONObject {
        val headers = apiHeaders().newBuilder().addAll(extraHeaders).build()
        val raw = try {
            when (method) {
                "POST" -> api.post(path, body ?: JSONObject(), headers)
                else -> api.get(path, headers)
            }
        } catch (error: DilarApiException) {
            throw fail(error)
        } catch (error: IOException) {
            throw DilarException(NETWORK_ERROR, cause = error)
        }
        return openIfEnvelope(raw)
    }

    // ============================== Chapter flow ==============================

    fun openChapter(releaseId: String, readerUrl: String): CachedChapter =
        loadChapter(releaseId, readerUrl, OPEN_CHAPTER_MIN_TTL_MS)

    fun freshImageUrl(readerUrl: String, imagePath: String): String {
        val releaseId = DilarUrls.releaseId(readerUrl)
            ?: throw DilarException(PAGE_ERROR)
        val chapter = loadChapter(releaseId, readerUrl, FRESH_IMAGE_MIN_TTL_MS)
        val pagePath = pageAssetPath(imagePath) ?: throw DilarException(PAGE_ERROR)
        return baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("uploads/releases")
            .addPathSegments(chapter.storageKey)
            .addPathSegment("hq")
            .addPathSegments(pagePath)
            .addQueryParameter("t", chapter.mediaToken)
            .build()
            .toString()
    }

    fun markViewed(releaseId: String) {
        runCatching {
            api.postAsync("/api/chapters/$releaseId/view", JSONObject(), apiHeaders())
        }
    }

    /**
     * Returns a fresh chapter, reusing a cached media token only while it is
     * valid for more than [minMediaTtlMs].
     */
    private fun loadChapter(
        releaseId: String,
        readerUrl: String,
        minMediaTtlMs: Long,
    ): CachedChapter = synchronized(lock) {
        cache[releaseId]?.let { cached ->
            if (cached.pages.isNotEmpty() && cached.mediaTokenExpiresAt - now() > minMediaTtlMs) {
                return cached
            }
        }
        val chapter = fetchChapter(releaseId, readerUrl)
        store(chapter)
        chapter
    }

    private fun fetchChapter(releaseId: String, readerUrl: String): CachedChapter {
        val path = "/api/chapters/$releaseId"
        val cached = cache[releaseId]
        var passToken = cached?.passToken.orEmpty()
        var passExpiresAt = cached?.passExpiresAt ?: 0L

        fun validPass(): String? = passToken.takeIf { it.isNotBlank() && passExpiresAt > now() }

        // First fetch carries a valid cached pass token, if any. If that token is
        // rejected (401/403), clear it, unlock once and retry.
        var sentPass = validPass()
        var response = try {
            fetchChapterOnce(path, sentPass)
        } catch (error: DilarApiException) {
            if (sentPass != null && (error.code == 401 || error.code == 403)) {
                passToken = ""
                passExpiresAt = 0L
                val unlocked = unlock(path)
                passToken = unlocked.token
                passExpiresAt = unlocked.expiresAt
                sentPass = validPass()
                fetchChapterJson(path, sentPass)
            } else {
                throw fail(error)
            }
        }

        var decryptPass = validPass().orEmpty()

        if (response.optBoolean("free_pass_required", false)) {
            // Locked: unlock when the cached pass token is missing/expired, then
            // re-fetch exactly once with the token.
            if (validPass() == null) {
                val unlocked = unlock(path)
                passToken = unlocked.token
                passExpiresAt = unlocked.expiresAt
            }
            decryptPass = passToken
            response = fetchChapterJson(path, decryptPass)
            if (response.optBoolean("free_pass_required", false)) {
                throw DilarException(FREE_PASS_ERROR)
            }
        } else if (response.optJSONObject("assets_enc") != null && validPass() == null) {
            // Assets without a pass flag: try a free unlock once. If it is
            // refused, decrypt the same response with an empty pass token.
            val unlocked = tryUnlock(path)
            if (unlocked != null) {
                passToken = unlocked.token
                passExpiresAt = unlocked.expiresAt
                decryptPass = passToken
                response = fetchChapterJson(path, decryptPass)
                if (response.optBoolean("free_pass_required", false)) {
                    throw DilarException(FREE_PASS_ERROR)
                }
            } else {
                passToken = ""
                passExpiresAt = 0L
                decryptPass = ""
            }
        } else {
            decryptPass = validPass().orEmpty()
        }

        val mediaToken = response.optString("media_token")
        val mediaTtlSeconds = response.optLong("media_token_expires_in", DEFAULT_MEDIA_TTL_SECONDS)
        val fetchedAt = now()
        val assets = parseChapterPages(response, decryptPass)

        return CachedChapter(
            releaseId = releaseId,
            seriesId = response.optString("series_id"),
            readerUrl = readerUrl,
            storageKey = assets.storageKey,
            pages = assets.pages,
            mediaToken = mediaToken,
            mediaTokenExpiresAt = fetchedAt + mediaTtlSeconds * 1000,
            passToken = passToken,
            passExpiresAt = passExpiresAt,
            fetchedAt = fetchedAt,
        )
    }

    private fun fetchChapterOnce(path: String, passToken: String?): JSONObject {
        val raw = try {
            api.get(path, chapterHeaders(passToken))
        } catch (error: IOException) {
            throw DilarException(NETWORK_ERROR, cause = error)
        }
        return openIfEnvelope(raw)
    }

    private fun fetchChapterJson(path: String, passToken: String?): JSONObject =
        try {
            fetchChapterOnce(path, passToken)
        } catch (error: DilarApiException) {
            throw fail(error)
        }

    private fun chapterHeaders(passToken: String?): Headers =
        if (passToken.isNullOrBlank()) {
            apiHeaders()
        } else {
            apiHeaders().newBuilder().add(PASS_HEADER, passToken).build()
        }

    /**
     * Attempts `unlock/free`. Returns null on a 403/`GRANT_DISABLED` refusal so
     * callers can decrypt with an empty pass token; other failures are mapped.
     */
    private fun tryUnlock(path: String): PassToken? {
        val raw = try {
            api.post("$path/unlock/free", JSONObject(), apiHeaders())
        } catch (error: DilarApiException) {
            if (error.code == 403 && isGrantDisabled(error.body)) return null
            throw fail(error)
        } catch (error: IOException) {
            throw DilarException(NETWORK_ERROR, cause = error)
        }
        val json = openIfEnvelope(raw)
        val token = json.optString("token")
        if (token.isBlank()) throw DilarException(FREE_PASS_ERROR)
        return PassToken(token, passExpiry(json))
    }

    private fun unlock(path: String): PassToken =
        tryUnlock(path) ?: throw DilarException(GRANT_DISABLED_ERROR)

    private fun passExpiry(json: JSONObject): Long {
        val expiresAt = json.optLong("expires_at", 0L)
        if (expiresAt > 0L) return expiresAt
        val ttlSeconds = json.optLong("ttl_seconds", 0L)
        if (ttlSeconds > 0L) return now() + ttlSeconds * 1000
        return now() + DEFAULT_PASS_TTL_MS
    }

    private fun parseChapterPages(response: JSONObject, passToken: String): PageAssets {
        val assets = response.optJSONObject("assets_enc")
        if (assets != null) {
            val payload = try {
                DilarCrypto.openAssets(assets, passToken, response.optString("media_token"))
            } catch (error: DilarCryptoException) {
                throw DilarException(CRYPTO_ERROR, cause = error)
            }
            return parser.parsePages(payload)
        }

        val pages = response.optJSONArray("pages")
        if (pages == null || pages.length() == 0) {
            throw DilarException(UNSUPPORTED_PAGES_ERROR)
        }
        return parser.parsePages(response)
    }

    /**
     * Accepts a raw page asset path (`1.webp`) or a full `/uploads/...` URL from
     * a 1.6.2 page cache.
     */
    private fun pageAssetPath(imagePath: String): String? {
        val trimmed = imagePath.trim()
        if (trimmed.isEmpty()) return null
        trimmed.toHttpUrlOrNull()?.let { url ->
            return url.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() }
        }
        return trimmed
            .substringBefore('?')
            .substringBefore('#')
            .trimStart('/')
            .takeIf { it.isNotBlank() }
    }

    private fun store(chapter: CachedChapter) {
        val cutoff = now() - CACHE_TTL_MS
        val iterator = cache.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.fetchedAt < cutoff) iterator.remove()
        }
        cache[chapter.releaseId] = chapter
        while (cache.size > MAX_CACHE_ENTRIES) {
            val oldest = cache.entries.minByOrNull { it.value.fetchedAt } ?: break
            cache.remove(oldest.key)
        }
    }

    // ============================== Envelope / errors ==============================

    private fun openIfEnvelope(json: JSONObject): JSONObject {
        if (!isEnvelope(json)) return json
        return try {
            DilarCrypto.openEnvelope(json, keyPair)
        } catch (error: DilarCryptoException) {
            throw DilarException(CRYPTO_ERROR, cause = error)
        }
    }

    private fun isEnvelope(json: JSONObject): Boolean =
        json.has("v") && json.has("e") && json.has("epk") &&
            json.has("iv") && json.has("ct") && json.has("tag")

    private fun isGrantDisabled(body: String): Boolean =
        runCatching { JSONObject(body).optString("code") == "GRANT_DISABLED" }.getOrDefault(false)

    private fun fail(error: DilarApiException): DilarException {
        val code = runCatching { JSONObject(error.body).optString("code") }.getOrNull().orEmpty()
        val message = when {
            code == "UNLOCK_REQUIRED" || code == "FREE_PASS_REQUIRED" -> FREE_PASS_ERROR
            code == "RATE_LIMITED" || error.code == 429 -> RATE_LIMIT_ERROR
            code == "NOT_FOUND" || error.code == 404 -> NOT_FOUND_ERROR
            code == "GRANT_DISABLED" -> GRANT_DISABLED_ERROR
            code == "SCHEME_UNSUPPORTED" -> SCHEME_ERROR
            isAppExclusive(code) -> APP_ONLY_ERROR
            else -> NETWORK_ERROR
        }
        return DilarException(message, error.code, error)
    }

    private fun isAppExclusive(code: String): Boolean {
        val normalized = code.lowercase(Locale.ROOT)
        return normalized == "app_exclusive" ||
            normalized == "app_only" ||
            normalized == "mobile_exclusive" ||
            normalized == "mobile_only" ||
            normalized.contains("exclusive")
    }

    private companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        const val LANGUAGE = "ar,en-US;q=0.9,en;q=0.8"
        const val PASS_HEADER = "X-Unlock-Free-Chapter"

        const val OPEN_CHAPTER_MIN_TTL_MS = 30_000L
        const val FRESH_IMAGE_MIN_TTL_MS = 60_000L
        const val DEFAULT_MEDIA_TTL_SECONDS = 300L
        const val DEFAULT_PASS_TTL_MS = 1_800_000L
        const val CACHE_TTL_MS = 30 * 60 * 1000L
        const val MAX_CACHE_ENTRIES = 8

        const val FREE_PASS_ERROR = "هذا الفصل يتطلب فتحًا مجانيًا. أعد المحاولة."
        const val RATE_LIMIT_ERROR = "تم تجاوز الحد. انتظر قليلًا ثم أعد المحاولة."
        const val NOT_FOUND_ERROR = "الفصل غير متوفر."
        const val GRANT_DISABLED_ERROR = "هذا الفصل غير متاح للقراءة."
        const val SCHEME_ERROR = "صيغة التشفير غير مدعومة. حدّث الإضافة."
        const val CRYPTO_ERROR = "تعذر فك تشفير صفحات الفصل. حدّث الإضافة."
        const val APP_ONLY_ERROR = "هذا الفصل متاح في تطبيق Dilar فقط."
        const val NETWORK_ERROR = "تعذر الاتصال بالموقع. أعد المحاولة."
        const val UNSUPPORTED_PAGES_ERROR = "صيغة صفحات هذا الفصل غير مدعومة."
        const val PAGE_ERROR = "تعذر تحميل الصفحة. أعد المحاولة."
    }
}
