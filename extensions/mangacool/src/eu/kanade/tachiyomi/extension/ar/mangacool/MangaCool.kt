package eu.kanade.tachiyomi.extension.ar.mangacool

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale

private object MangaCoolCookies {
    @Volatile var siteCookie: String? = null
    @Volatile var imageCookie: String? = null
}

class MangaCool : HttpSource() {

    override val name = "MangaCool"
    override val baseUrl = "https://mangacool.net"
    override val lang = "ar"
    override val supportsLatest = true

    private val apiUrl = "https://api.mangacool.net/api"
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    override val client: OkHttpClient by lazy {
        network.client.newBuilder()
            .addInterceptor { chain ->
                val cookie = MangaCoolCookies.siteCookie
                val request = if (cookie.isNullOrBlank() || chain.request().header("Cookie") != null) {
                    chain.request()
                } else {
                    chain.request().newBuilder().header("Cookie", cookie).build()
                }
                chain.proceed(request)
            }
            .build()
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", USER_AGENT)
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")

    private val apiHeaders: Headers by lazy {
        headers.newBuilder()
            .add("Accept", "application/json")
            .add("Referer", "$baseUrl/")
            .add("Origin", baseUrl)
            .add("x-app-source", "mangacool")
            .build()
    }

    override suspend fun getPopularManga(page: Int): MangasPage {
        val body = get("$apiUrl/manga?sort=views&page=$page&limit=24", apiHeaders)
        return parseMangaList(body)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val body = get("$apiUrl/manga?sort=updated_at&page=$page&limit=24", apiHeaders)
        return parseMangaList(body)
    }

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) return getPopularManga(page)
        val encoded = URLEncoder.encode(query, "UTF-8")
        val body = get("$apiUrl/manga?search=$encoded&sort=views&page=$page&limit=24", apiHeaders)
        return parseMangaList(body)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (!fetchDetails && !fetchChapters) {
            return SMangaUpdate(manga, chapters)
        }

        val slug = manga.url.removePrefix("/manga/")
        val body = get("$apiUrl/manga/slug/$slug", apiHeaders)
        val item = JSONObject(body).getJSONObject("data")

        val updatedManga = if (fetchDetails) parseMangaDetails(item, manga) else manga
        val updatedChapters = if (fetchChapters) parseChapters(item, slug) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val pageUrl = baseUrl + chapter.url

        // The reader now uses a Turnstile + proof-of-work gate. Let the site's
        // own JavaScript solve it in a WebView, then collect the loaded images.
        val result = ChallengeWebView.loadPages(
            chapterUrl = pageUrl,
            imageSelector = "div.manga-page img",
            userAgent = USER_AGENT,
            minImages = 2,
            minElapsedMs = 15_000L,
            stablePollsRequired = 8,
            maxWaitMs = 45_000L,
        ) ?: throw Exception(
            "تعذر تجاوز بوابة القارئ. افتح الفصل في WebView مرة واحدة ثم أعد المحاولة.",
        )

        MangaCoolCookies.siteCookie = result.cookie
        MangaCoolCookies.imageCookie = result.imageCookie

        return result.images.distinct().mapIndexed { index, url ->
            Page(index, imageUrl = url)
        }
    }

    override fun getMangaUrl(manga: SManga): String = baseUrl + manga.url
    override fun getChapterUrl(chapter: SChapter): String = baseUrl + chapter.url

    override fun imageRequest(page: Page): Request {
        val url = page.imageUrl ?: page.url ?: throw Exception("Missing image URL")
        val builder = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
        MangaCoolCookies.imageCookie?.takeIf { it.isNotBlank() }?.let {
            builder.set("Cookie", it)
        }
        return GET(url, builder.build())
    }

    private suspend fun get(url: String, requestHeaders: Headers = headers): String {
        return client.newCall(GET(url, requestHeaders)).await().use { response ->
            if (!response.isSuccessful) {
                throw Exception("HTTP ${response.code} for $url")
            }
            response.body.string()
        }
    }

    private fun parseMangaList(body: String): MangasPage {
        val root = JSONObject(body)
        if (!root.optBoolean("success")) {
            throw Exception("MangaCool API error")
        }

        val data = root.getJSONObject("data")
        val array = data.optJSONArray("mangas") ?: JSONArray()

        val mangas = (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val slug = item.optString("slug")
            if (slug.isBlank()) return@mapNotNull null

            SManga.create().apply {
                url = "/manga/$slug"
                title = item.optString("title_ar")
                    .ifBlank { item.optString("title") }
                thumbnail_url = item.optString("cover_image")
                genre = item.optJSONArray("display_tags").tagNames()
                    .ifBlank { item.optJSONArray("Tags").tagNames() }
                description = item.optString("description_cool")
                    .ifBlank { item.optString("description_sid") }
                status = parseStatus(item.optString("status"))
                initialized = true
            }
        }

        val pagination = data.optJSONObject("pagination")
        val page = pagination?.optInt("page", 1) ?: 1
        val totalPages = pagination?.optInt("totalPages", 1) ?: 1

        return MangasPage(mangas, page < totalPages)
    }

    private fun parseMangaDetails(item: JSONObject, manga: SManga): SManga {
        return SManga.create().apply {
            url = manga.url
            title = item.optString("title_ar")
                .ifBlank { item.optString("title") }
                .ifBlank { manga.title }
            thumbnail_url = item.optString("cover_image")
            author = item.optString("author").takeUnless { it.equals("unknown", ignoreCase = true) }.orEmpty()
            description = item.optString("description")
                .ifBlank { item.optString("description_cool") }
                .ifBlank { item.optString("description_sid") }
            genre = item.optJSONArray("Tags").tagNames()
                .ifBlank { item.optJSONArray("display_tags").tagNames() }
            status = parseStatus(item.optString("status"))
            initialized = true
        }
    }

    private fun parseChapters(item: JSONObject, slug: String): List<SChapter> {
        val array = item.optJSONArray("MangaChapters") ?: JSONArray()
        val chapters = mutableListOf<SChapter>()

        for (index in 0 until array.length()) {
            val chapter = array.optJSONObject(index) ?: continue
            if (chapter.optInt("visible", 1) == 0) continue

            val number = chapter.optString("chapter_number")
            if (number.isBlank()) continue

            chapters.add(
                SChapter.create().apply {
                    url = "/reader/$slug/$number"
                    name = "الفصل $number"
                    chapter_number = number.toFloatOrNull() ?: -1f
                    date_upload = parseDate(
                        chapter.optString("release_date")
                            .ifBlank { chapter.optString("created_at") },
                    )
                },
            )
        }

        return chapters.sortedByDescending { it.chapter_number }
    }

    private fun parseStatus(value: String?): Int {
        return when (value?.lowercase(Locale.US)) {
            "ongoing" -> SManga.ONGOING
            "completed" -> SManga.COMPLETED
            "hiatus", "on_hiatus" -> SManga.ON_HIATUS
            "cancelled", "canceled" -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }
    }

    private fun parseDate(value: String?): Long {
        if (value.isNullOrBlank() || value.length < 10) return 0L
        return try {
            dateFormat.parse(value.substring(0, 10))?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun JSONArray?.tagNames(): String {
        if (this == null) return ""
        return (0 until length()).mapNotNull { index ->
            optJSONObject(index)?.optString("name")?.takeIf { it.isNotBlank() }
        }.joinToString(", ")
    }

    private companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; SM-A137F) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
