package eu.kanade.tachiyomi.extension.ar.mangaswat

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
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class MangaSwat : HttpSource() {

    override val name = "MangaSwat"
    override val baseUrl = "https://meshmanga.com"
    override val lang = "ar"
    override val supportsLatest = true

    // Matches the source id used by the official Keiyoushi build.
    override val versionId = 2

    // The website is served from meshmanga.com, but its app API (and the
    // chapter images) live on this host.
    private val apiUrl = "https://appswat.com/v2/api/v2"
    private val appHost = "appswat.com"

    @Volatile
    private var cachedGenres: List<Pair<Int, String>>? = null

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("User-Agent", USER_AGENT)
        .add("Accept", "application/json, text/plain, */*")
        .add("Origin", baseUrl)
        .add("Referer", "$baseUrl/")

    private val apiHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Accept", "application/json, text/plain, */*")
            .set("Origin", baseUrl)
            .set("Referer", "$baseUrl/")
            .build()
    }

    // ============================== Popular / Latest ==============================

    override suspend fun getPopularManga(page: Int): MangasPage =
        getMangaList("series/", page, listOf("order_by" to "-followers_count"))

    override suspend fun getLatestUpdates(page: Int): MangasPage =
        getMangaList("series/releases/", page)

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        val params = mutableListOf<Pair<String, String>>()
        if (query.isNotBlank()) params.add("search" to query.trim())
        filters.filterIsInstance<UrlFilter>().forEach { it.addTo(params) }
        return getMangaList("series/", page, params)
    }

    private suspend fun getMangaList(
        path: String,
        page: Int,
        params: List<Pair<String, String>> = emptyList(),
    ): MangasPage {
        val builder = "$apiUrl/$path".toHttpUrl().newBuilder()
            .addQueryParameter("page_size", "100")
            .addQueryParameter("page", page.toString())
        params.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return parseList(getJson(builder.build().toString()))
    }

    private fun parseList(root: JSONObject): MangasPage {
        val results = root.optJSONArray("results") ?: JSONArray()
        val mangas = buildList {
            for (index in 0 until results.length()) {
                val item = results.optJSONObject(index) ?: continue
                add(item.toSManga())
            }
        }
        return MangasPage(mangas, !root.isNull("next"))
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

        val updatedManga = if (fetchDetails) getDetails(manga.url) else manga
        val updatedChapters = if (fetchChapters) getChapters(manga.url) else chapters
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private suspend fun getDetails(id: String): SManga =
        getJson("$apiUrl/series/$id/").toSManga()

    private suspend fun getChapters(id: String): List<SChapter> {
        val chapters = mutableListOf<SChapter>()
        var page = 1
        while (page <= MAX_CHAPTER_PAGES) {
            val url = "$apiUrl/series/$id/chapters/".toHttpUrl().newBuilder()
                .addQueryParameter("order_by", "-order")
                .addQueryParameter("page_size", "200")
                .addQueryParameter("page", page.toString())
                .build()
            val root = getJson(url.toString())
            val results = root.optJSONArray("results") ?: JSONArray()
            for (index in 0 until results.length()) {
                results.optJSONObject(index)?.let { chapters.add(it.toSChapter()) }
            }
            if (root.isNull("next") || results.length() == 0) break
            page++
        }
        return chapters.distinctBy { it.url }
    }

    // ============================== Pages ==============================

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterId = chapter.url.removePrefix("/chapters/").substringBefore("/")
        val root = getJson("$apiUrl/chapters/$chapterId/")
        val images = root.optJSONArray("images") ?: JSONArray()
        val sorted = (0 until images.length())
            .mapNotNull { images.optJSONObject(it) }
            .sortedBy { it.optInt("order", Int.MAX_VALUE) }

        return sorted.mapIndexed { index, image ->
            Page(index, imageUrl = image.optString("image").toAppHost())
        }
    }

    // ============================== Filters ==============================

    override fun getFilterList(): FilterList {
        val genres = cachedGenres
            ?: runCatching { fetchGenres() }.getOrNull().orEmpty().also { cachedGenres = it }

        val filters = mutableListOf<Filter<*>>(
            SortFilter(),
            CheckBoxGroup("النوع", "type", TYPE_OPTIONS),
            CheckBoxGroup("الحالة", "status", STATUS_OPTIONS),
        )
        if (genres.isNotEmpty()) filters += GenreFilter(genres)
        return FilterList(filters)
    }

    private fun fetchGenres(): List<Pair<Int, String>> {
        val array = getJsonArray("$apiUrl/genres/")
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val name = item.optString("name").trim()
                if (name.isNotEmpty()) add(item.optInt("id") to name)
            }
        }
    }

    private interface UrlFilter {
        fun addTo(params: MutableList<Pair<String, String>>)
    }

    private class SortFilter :
        Filter.Sort("الترتيب حسب", SORT_LABELS, Selection(0, false)),
        UrlFilter {
        override fun addTo(params: MutableList<Pair<String, String>>) {
            val selection = state ?: return
            val field = SORT_FIELDS[selection.index]
            params.add("order_by" to if (selection.ascending) field else "-$field")
        }
    }

    private class CheckBoxOption(name: String, val value: Int) : Filter.CheckBox(name)

    private class CheckBoxGroup(
        name: String,
        private val param: String,
        options: List<Pair<String, Int>>,
    ) : Filter.Group<CheckBoxOption>(name, options.map { CheckBoxOption(it.first, it.second) }),
        UrlFilter {
        override fun addTo(params: MutableList<Pair<String, String>>) {
            state.filter { it.state }.forEach {
                params.add(param to it.value.toString())
            }
        }
    }

    private class GenreFilter(genres: List<Pair<Int, String>>) :
        Filter.Select<String>(
            "التصنيف",
            arrayOf("الكل") + genres.map { it.second }.toTypedArray(),
        ),
        UrlFilter {
        private val ids = genres.map { it.first }

        override fun addTo(params: MutableList<Pair<String, String>>) {
            if (state > 0) params.add("genres" to ids[state - 1].toString())
        }
    }

    // ============================== Parsing ==============================

    private fun JSONObject.toSManga(): SManga {
        val item = this
        val id = item.optInt("id").takeIf { it > 0 } ?: item.optInt("serie_id")
        return SManga.create().apply {
            url = id.toString()
            title = item.optString("title")
            thumbnail_url = item.optJSONObject("poster")?.optString("medium")?.toAppHost()
            description = item.stringOrNull("story")
            author = item.optJSONObject("author")?.stringOrNull("name")
            artist = item.optJSONObject("artist")?.stringOrNull("name")
            genre = item.optJSONArray("genres").toNameList()
            status = when (item.optJSONObject("status")?.optInt("id") ?: item.optInt("status_id")) {
                79 -> SManga.ONGOING
                80 -> SManga.COMPLETED
                81 -> SManga.ON_HIATUS
                else -> SManga.UNKNOWN
            }
        }
    }

    private fun JSONObject.toSChapter(): SChapter {
        val item = this
        val id = item.optInt("id")
        val slug = item.optString("slug")
        return SChapter.create().apply {
            url = "/chapters/$id/$slug/"
            name = item.optString("chapter").ifBlank { "Chapter $id" }
            date_upload = parseDate(item.optString("created_at"))
        }
    }

    private fun JSONArray?.toNameList(): String {
        if (this == null) return ""
        return buildList {
            for (index in 0 until this@toNameList.length()) {
                this@toNameList.optJSONObject(index)
                    ?.optString("name")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { add(it) }
            }
        }.joinToString()
    }

    private fun JSONObject.stringOrNull(key: String): String? =
        opt(key)
            ?.takeUnless { it == JSONObject.NULL }
            ?.toString()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "null" }

    private fun String.toAppHost(): String =
        toHttpUrlOrNull()?.newBuilder()?.host(appHost)?.build()?.toString() ?: this

    private fun parseDate(value: String): Long {
        if (value.isBlank()) return 0L
        val clean = value.substringBefore('.').let { if (it.endsWith("Z")) it else "${it}Z" }
        return try {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(clean)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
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

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/series/${manga.url}"

    override fun getChapterUrl(chapter: SChapter): String {
        val id = chapter.url.removePrefix("/chapters/").substringBefore("/")
        return "$baseUrl/chapter/$id"
    }

    private companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val MAX_CHAPTER_PAGES = 100

        val SORT_LABELS = arrayOf(
            "المتابعين",
            "المشاهدات",
            "التقييم",
            "عدد الفصول",
            "تاريخ الإضافة",
            "الاسم",
        )

        val SORT_FIELDS = arrayOf(
            "followers_count",
            "views_count",
            "rating",
            "chapters_count",
            "created_at",
            "title",
        )

        val TYPE_OPTIONS = listOf(
            "مانهوا كوري" to 131,
            "مانها صيني" to 132,
            "مانجا ياباني" to 133,
            "ياباني ملون" to 136,
            "كوميكس" to 134,
            "ويبتون انجليزي" to 137,
        )

        val STATUS_OPTIONS = listOf(
            "مستمر" to 79,
            "مكتمل" to 80,
            "متوقف مؤقت" to 81,
        )
    }
}
