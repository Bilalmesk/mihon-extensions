package eu.kanade.tachiyomi.extension.ar.azora

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

class Azora : HttpSource() {

    override val name = "Azora"
    override val baseUrl = "https://azorafly.com"
    override val lang = "ar"
    override val supportsLatest = true

    // Matches the source id used by the official Keiyoushi build.
    override val versionId = 2

    private val apiUrl = "https://api.azorafly.com"

    // The feed sometimes returns pages that contain only novels.
    private val skippedPages = ConcurrentHashMap<String, Int>()

    @Volatile
    private var cachedGenres: List<Pair<Int, String>>? = null

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("User-Agent", USER_AGENT)
        .add("Referer", "$baseUrl/")

    private val apiHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Accept", "application/json, text/plain, */*")
            .build()
    }

    // ============================== Popular / Latest ==============================

    override suspend fun getPopularManga(page: Int): MangasPage = getMangaList(page, "", false)

    override suspend fun getLatestUpdates(page: Int): MangasPage = getMangaList(page, "", true)

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
        getMangaList(page, query, false, filters)

    private suspend fun getMangaList(
        page: Int,
        query: String,
        latest: Boolean,
        filters: FilterList? = null,
    ): MangasPage {
        val orderBy = if (latest) "lastChapterAddedAt" else "totalViews"
        val key = queryUrl(1, query, orderBy, filters)
            .newBuilder()
            .removeAllQueryParameters("page")
            .build()
            .toString()

        var skipped = if (page <= 1) 0 else skippedPages[key] ?: 0
        while (true) {
            val url = queryUrl(page + skipped, query, orderBy, filters)
            val root = getJson(url.toString())
            val posts = root.optJSONArray("posts") ?: JSONArray()
            val mangas = buildList {
                for (index in 0 until posts.length()) {
                    val post = posts.optJSONObject(index) ?: continue
                    if (post.isNovel()) continue
                    add(post.toSManga())
                }
            }

            val total = root.optInt("totalCount", 0)
            val hasNext = (page + skipped) * PER_PAGE < total
            if (mangas.isNotEmpty() || !hasNext || skipped >= MAX_SKIPPED_PAGES) {
                if (hasNext && skipped > 0) skippedPages[key] = skipped else skippedPages.remove(key)
                return MangasPage(mangas, hasNext)
            }
            skipped++
        }
    }

    private fun queryUrl(
        page: Int,
        query: String,
        orderBy: String,
        filters: FilterList?,
    ): HttpUrl {
        val builder = "$apiUrl/api/query".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("perPage", PER_PAGE.toString())
            .addQueryParameter("searchTerm", query.trim())

        if (filters == null) {
            builder.addQueryParameter("orderBy", orderBy)
            builder.addQueryParameter("orderDirection", "desc")
        } else {
            filters.filterIsInstance<UrlFilter>().forEach { it.addTo(builder) }
        }

        return builder.build()
    }

    // ============================== Details / Chapters ==============================

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (!fetchDetails && !fetchChapters) {
            return SMangaUpdate(manga, chapters)
        }

        val slug = manga.url.substringBeforeLast("#")
        val root = getJson("$apiUrl/api/post?postSlug=${URLEncoder.encode(slug, "UTF-8")}")
        val post = root.getJSONObject("post")
        if (post.isNovel()) throw Exception("Novels are not supported")

        val updatedManga = if (fetchDetails) post.toSManga() else manga
        val updatedChapters = if (fetchChapters) getChapterList(post, slug) else chapters
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private suspend fun getChapterList(post: JSONObject, seriesSlug: String): List<SChapter> {
        val embedded = post.optJSONArray("chapters")
        val array = if (embedded != null && embedded.length() > 0) {
            embedded
        } else {
            runCatching {
                getJson("$apiUrl/api/chapters?postId=${post.optInt("id")}")
                    .getJSONObject("post")
                    .optJSONArray("chapters")
            }.getOrNull()
        }
        if (array == null) return emptyList()

        return buildList {
            for (index in 0 until array.length()) {
                val chapter = array.optJSONObject(index) ?: continue
                if (chapter.isLocked()) continue
                add(chapter.toSChapter(seriesSlug))
            }
        }.sortedByDescending { it.date_upload }
    }

    // ============================== Pages ==============================

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterId = chapter.url.substringAfterLast("#").toIntOrNull()
            ?: throw Exception("Refresh the chapter list")

        val data = getJson("$apiUrl/api/chapter?chapterId=$chapterId").getJSONObject("chapter")
        if (data.optBoolean("isShortLinkLocked")) throw Exception("Chapter locked (short link)")
        if (data.optBoolean("isLockedByCoins")) throw Exception("Chapter locked (coins required)")
        if (data.optBoolean("isPermanentlyLocked")) throw Exception("Chapter permanently locked")

        val images = data.optJSONArray("images") ?: JSONArray()
        val sorted = (0 until images.length())
            .mapNotNull { images.optJSONObject(it) }
            .sortedBy { it.optInt("order", Int.MAX_VALUE) }

        return sorted.mapIndexed { index, image ->
            Page(index, imageUrl = image.optString("url").replace(" ", "%20"))
        }
    }

    // ============================== Filters ==============================

    override fun getFilterList(): FilterList {
        val genres = cachedGenres
            ?: runCatching { fetchGenres() }.getOrNull().orEmpty().also { cachedGenres = it }

        val filters = mutableListOf<Filter<*>>(
            SelectFilter("الحالة", "seriesStatus", STATUS_OPTIONS),
            SelectFilter("النوع", "seriesType", TYPE_OPTIONS),
            SelectFilter("الترتيب", "orderBy", SORT_OPTIONS, "lastChapterAddedAt"),
            SelectFilter("اتجاه الترتيب", "orderDirection", DIRECTION_OPTIONS, "desc"),
        )

        if (genres.isNotEmpty()) {
            filters += Filter.Separator()
            filters += Filter.Header("التصنيفات")
            filters += GenreFilter(genres)
        }

        return FilterList(filters)
    }

    private fun fetchGenres(): List<Pair<Int, String>> {
        val array = getJsonArray("$apiUrl/api/genres")
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val name = item.optString("name").trim()
                if (name.isNotEmpty()) add(item.optInt("id") to name)
            }
        }
    }

    private interface UrlFilter {
        fun addTo(builder: HttpUrl.Builder)
    }

    private class SelectFilter(
        name: String,
        private val key: String,
        private val options: List<Pair<String, String>>,
        defaultValue: String? = null,
    ) : Filter.Select<String>(
        name,
        options.map { it.first }.toTypedArray(),
        options.indexOfFirst { it.second == defaultValue }.takeIf { it >= 0 } ?: 0,
    ),
        UrlFilter {
        override fun addTo(builder: HttpUrl.Builder) {
            val value = options[state].second
            if (value.isNotEmpty()) builder.addQueryParameter(key, value)
        }
    }

    private class GenreOption(name: String, val id: Int) : Filter.CheckBox(name)

    private class GenreFilter(genres: List<Pair<Int, String>>) :
        Filter.Group<GenreOption>("التصنيفات", genres.map { GenreOption(it.second, it.first) }),
        UrlFilter {
        override fun addTo(builder: HttpUrl.Builder) {
            val ids = state.filter { it.state }.joinToString(",") { it.id.toString() }
            if (ids.isNotEmpty()) builder.addQueryParameter("genreIds", ids)
        }
    }

    // ============================== Parsing ==============================

    private fun JSONObject.toSManga(): SManga {
        val post = this
        val id = post.optInt("id")
        val slug = post.optString("slug")
        return SManga.create().apply {
            url = "$slug#$id"
            title = post.optString("postTitle").ifBlank { slug }
            thumbnail_url = post.stringOrNull("featuredImage")
            author = post.stringOrNull("author")
            artist = post.stringOrNull("artist")
            description = buildDescription(post)
            genre = buildGenres(post)
            status = when (post.optString("seriesStatus").uppercase(Locale.US)) {
                "ONGOING", "COMING_SOON", "MASS_RELEASED" -> SManga.ONGOING
                "COMPLETED" -> SManga.COMPLETED
                "CANCELLED", "DROPPED" -> SManga.CANCELLED
                else -> SManga.UNKNOWN
            }
        }
    }

    private fun JSONObject.toSChapter(seriesSlug: String): SChapter {
        val chapter = this
        val id = chapter.optInt("id")
        val slug = chapter.optString("slug")
        val number = chapter.opt("number")?.toString()?.removeSuffix(".0").orEmpty()
        val title = chapter.stringOrNull("title")
        return SChapter.create().apply {
            url = "/series/$seriesSlug/$slug#$id"
            name = buildString {
                append("Chapter ").append(number.ifBlank { "?" })
                if (!title.isNullOrBlank()) append(" - ").append(title)
            }
            date_upload = parseDate(chapter.optString("createdAt"))
        }
    }

    private fun buildDescription(post: JSONObject): String {
        val description = post.stringOrNull("postContent")
            ?.let { Jsoup.parse(it.replace("\n", "<br>")).text() }
            .orEmpty()
        val alternative = post.stringOrNull("alternativeTitles")

        return buildString {
            append(description)
            if (!alternative.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("Alternative Names: ").append(alternative)
            }
        }.trim()
    }

    private fun buildGenres(post: JSONObject): String = buildList {
        when (post.optString("seriesType").uppercase(Locale.US)) {
            "MANGA" -> add("Manga")
            "MANHUA" -> add("Manhua")
            "MANHWA" -> add("Manhwa")
        }
        post.optJSONArray("genres")?.let { array ->
            for (index in 0 until array.length()) {
                array.optJSONObject(index)
                    ?.optString("name")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { add(it) }
            }
        }
    }.distinct().joinToString()

    private fun JSONObject.isNovel(): Boolean =
        optBoolean("isNovel", false) || optString("seriesType").equals("novel", true)

    private fun JSONObject.isLocked(): Boolean =
        optBoolean("isLocked", false) ||
            optBoolean("isTimeLocked", false) ||
            (optInt("price", 0) > 0 && !optBoolean("chapterPurchased", false))

    private fun JSONObject.stringOrNull(key: String): String? =
        opt(key)
            ?.takeUnless { it == JSONObject.NULL }
            ?.toString()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "null" }

    private fun parseDate(value: String): Long {
        if (value.isBlank()) return 0L
        for (pattern in DATE_PATTERNS) {
            try {
                return SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(value)?.time ?: continue
            } catch (_: Exception) {
            }
        }
        return 0L
    }

    // ============================== Network ==============================

    private suspend fun getJson(url: String): JSONObject =
        client.newCall(GET(url, apiHeaders)).await().use { response ->
            if (!response.isSuccessful) throw Exception("HTTP ${response.code}")
            JSONObject(response.body.string())
        }

    private fun getJsonArray(url: String): JSONArray =
        client.newCall(GET(url, apiHeaders)).execute().use { response ->
            if (!response.isSuccessful) throw Exception("HTTP ${response.code}")
            JSONArray(response.body.string())
        }

    // ============================== URLs ==============================

    override fun getMangaUrl(manga: SManga): String =
        "$baseUrl/series/${manga.url.substringBeforeLast("#")}"

    override fun getChapterUrl(chapter: SChapter): String =
        baseUrl + chapter.url.substringBeforeLast("#")

    private companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val PER_PAGE = 18
        const val MAX_SKIPPED_PAGES = 20

        val DATE_PATTERNS = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
        )

        val STATUS_OPTIONS = listOf(
            "الكل" to "",
            "مستمر" to "ONGOING",
            "مكتمل" to "COMPLETED",
            "ملغي" to "CANCELLED",
            "متوقف" to "DROPPED",
            "قريباً" to "COMING_SOON",
            "صدر بالجملة" to "MASS_RELEASED",
        )

        val TYPE_OPTIONS = listOf(
            "الكل" to "",
            "مانجا" to "MANGA",
            "مانها" to "MANHUA",
            "مانهوا" to "MANHWA",
            "روسي" to "RUSSIAN",
            "إسباني" to "SPANISH",
        )

        val SORT_OPTIONS = listOf(
            "آخر فصل" to "lastChapterAddedAt",
            "المشاهدات" to "totalViews",
            "تاريخ الإضافة" to "createdAt",
            "عدد الفصول" to "chaptersCount",
            "أبجدي" to "postTitle",
        )

        val DIRECTION_OPTIONS = listOf(
            "تنازلي" to "desc",
            "تصاعدي" to "asc",
        )
    }
}
