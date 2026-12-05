package eu.kanade.tachiyomi.extension.ar.dilar

import eu.kanade.tachiyomi.network.GET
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
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal const val DILAR_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; SM-A137F) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

private object DilarCookies {
    private const val TTL_MS = 180_000L

    @Volatile var imageCookie: String? = null

    private val byChapter = java.util.concurrent.ConcurrentHashMap<String, ChapterPages>()

    private data class ChapterPages(val pages: Map<String, String>, val at: Long)

    fun store(chapter: String, pages: Map<String, String>) {
        if (pages.isEmpty()) return
        byChapter[chapter] = ChapterPages(pages, System.currentTimeMillis())
        if (byChapter.size > 4) {
            byChapter.entries.minByOrNull { it.value.at }?.takeIf { it.key != chapter }?.let {
                byChapter.remove(it.key)
            }
        }
    }

    fun pages(chapter: String?): Map<String, String>? {
        if (chapter == null) return null
        val entry = byChapter[chapter] ?: return null
        if (System.currentTimeMillis() - entry.at >= TTL_MS) return null
        return entry.pages
    }

    fun lookup(chapter: String?, url: String): String? = pages(chapter)?.get(url)
}

class Dilar : HttpSource() {

    override val name = "Dilar"
    override val baseUrl = "https://dilar.tube"
    override val lang = "ar"
    override val supportsLatest = true

    // Matches the source id used by the official Keiyoushi build.
    override val versionId = 2

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("User-Agent", DILAR_USER_AGENT)
        .add("Referer", "$baseUrl/")
        .add("Accept", "application/json, text/plain, */*")
        .add("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
        .add("X-Requested-With", "XMLHttpRequest")
        .add("Sec-Fetch-Dest", "empty")
        .add("Sec-Fetch-Mode", "cors")
        .add("Sec-Fetch-Site", "same-origin")

    override suspend fun getPopularManga(page: Int): MangasPage {
        val root = getJson("$baseUrl/api/rankings")
        val array = root.optJSONArray("topSeries") ?: JSONArray()
        val mangas = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                if (item.isNovel()) continue
                add(item.toSManga())
            }
        }
        return MangasPage(mangas, false)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val root = getJson("$baseUrl/api/series?page=$page")
        val array = root.optJSONArray("series") ?: JSONArray()
        val mangas = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                if (item.isNovel()) continue
                add(item.toSManga())
            }
        }
        val current = root.optInt("currentPage", page)
        val total = root.optInt("totalPages", page)
        return MangasPage(mangas, current < total)
    }

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        val type = filters.filterIsInstance<TypeFilter>().firstOrNull()
        val categories = filters.filterIsInstance<CategoryFilter>()
        val body = JSONObject().apply {
            put("query", query)
            put("page", page)
            put(
                "seriesType",
                includeExclude(
                    type?.included.orEmpty(),
                    type?.excluded.orEmpty() + NOVEL_TYPE,
                ),
            )
            put(
                "categories",
                includeExclude(
                    categories.flatMap { it.included }.mapNotNull { it.toIntOrNull() },
                    categories.flatMap { it.excluded }.mapNotNull { it.toIntOrNull() },
                ),
            )
            put("oneshot", filters.filterIsInstance<OneshotFilter>().firstOrNull()?.state ?: false)
            put(
                "storyStatus",
                includeExclude(
                    filters.filterIsInstance<StoryStatusFilter>().firstOrNull()?.checked.orEmpty(),
                    emptyList(),
                ),
            )
            put(
                "translationStatus",
                includeExclude(
                    filters.filterIsInstance<TranslationStatusFilter>().firstOrNull()?.checked.orEmpty(),
                    emptyList(),
                ),
            )
            put(
                "over17",
                filters.filterIsInstance<Over17Filter>().firstOrNull()?.toValue() ?: JSONObject.NULL,
            )
        }

        val response = ApiWebView.post("$baseUrl/api/search/filter", body.toString())
            ?: throw checkRequired()
        val root = JSONObject(response)
        val rows = root.optJSONArray("rows") ?: JSONArray()
        val mangas = buildList {
            for (index in 0 until rows.length()) {
                val item = rows.optJSONObject(index) ?: continue
                if (item.isNovel()) continue
                add(item.toSManga())
            }
        }
        val total = root.optInt("total", 0)
        val current = root.optInt("page", page)
        val perPage = root.optInt("perPage", 24)
        return MangasPage(mangas, total > current * perPage)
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

        val id = manga.url.substringBeforeLast("/")
        val updatedManga = if (fetchDetails) {
            getJson("$baseUrl/api/series/$id").toSManga()
        } else {
            manga
        }

        val updatedChapters = if (fetchChapters) {
            val root = getJson("$baseUrl/api/series/$id/chapters")
            val array = root.optJSONArray("chapters") ?: JSONArray()
            parseChapters(array, updatedManga.url)
        } else {
            chapters
        }

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val readerUrl = getChapterUrl(chapter)
        val result = ReaderWebView.loadPages(
            chapterUrl = readerUrl,
            userAgent = DILAR_USER_AGENT,
            stablePollsRequired = 3,
        ) ?: throw Exception("تعذر قراءة صفحات الفصل. أعد المحاولة.")

        DilarCookies.imageCookie = result.imageCookie

        val images = result.images.distinct()
        DilarCookies.store(readerUrl, images.associateBy { stripMediaToken(it) })

        return images.mapIndexed { index, imageUrl ->
            Page(index, url = readerUrl, imageUrl = stripMediaToken(imageUrl))
        }
    }

    private val pageRefreshLock = Any()

    private fun freshPages(chapterUrl: String?): Map<String, String>? {
        if (chapterUrl.isNullOrBlank()) return null
        DilarCookies.pages(chapterUrl)?.let { return it }
        synchronized(pageRefreshLock) {
            DilarCookies.pages(chapterUrl)?.let { return it }
            val result = runCatching {
                ReaderWebView.loadPages(chapterUrl, DILAR_USER_AGENT)
            }.getOrNull() ?: return null
            val pages = result.images.associateBy { stripMediaToken(it) }
            DilarCookies.imageCookie = result.imageCookie
            DilarCookies.store(chapterUrl, pages)
            return pages
        }
    }

    private fun stripMediaToken(url: String): String = runCatching {
        url.toHttpUrl().newBuilder().removeAllQueryParameters("t").build().toString()
    }.getOrDefault(url)

    // ============================== Filters ==============================

    override fun getFilterList(): FilterList {
        val filters = mutableListOf<Filter<*>>(
            TypeFilter(),
            StoryStatusFilter(),
            TranslationStatusFilter(),
            OneshotFilter(),
            Over17Filter(),
        )
        CATEGORY_GROUPS.forEach { (name, options) ->
            filters += CategoryFilter(name, options)
        }
        return FilterList(filters)
    }

    // ============================== Parsing ==============================

    private fun JSONObject.toSManga(): SManga {
        val item = this
        val id = item.optString("id")
        val title = item.optString("title")
        val cover = item.optString("cover").takeUnless { it.isBlank() || it == "null" }

        return SManga.create().apply {
            url = "$id/$title"
            this.title = title
            thumbnail_url = cover?.let { "$baseUrl/uploads/manga/cover/$id/large_${it.substringBeforeLast(".")}.webp" }
            description = item.optString("summary").takeUnless { it.isBlank() || it == "null" }
            author = item.staffNames("Author")
            artist = item.staffNames("Artist")
            genre = item.optJSONArray("categories").names()
            status = when (item.optString("translation_status")) {
                "ongoing" -> SManga.ONGOING
                "completed" -> SManga.COMPLETED
                "dropped" -> SManga.CANCELLED
                "hiatus" -> SManga.ON_HIATUS
                else -> SManga.UNKNOWN
            }
        }
    }

    private fun JSONObject.staffNames(role: String): String {
        val staff = optJSONArray("staff") ?: return ""
        return buildList {
            for (index in 0 until staff.length()) {
                val member = staff.optJSONObject(index) ?: continue
                val memberRole = member.optJSONObject("Staff")?.optString("role")
                if (memberRole == role) {
                    val name = member.optString("name").trim()
                    if (name.isNotEmpty()) add(name)
                }
            }
        }.joinToString(", ")
    }

    private fun JSONArray?.names(): String {
        if (this == null) return ""
        return buildList {
            for (index in 0 until length()) {
                optJSONObject(index)
                    ?.optString("name")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { add(it) }
            }
        }.joinToString(", ")
    }

    private fun parseChapters(array: JSONArray, mangaUrl: String): List<SChapter> {
        val chapters = mutableListOf<SChapter>()
        for (index in 0 until array.length()) {
            val chapter = array.optJSONObject(index) ?: continue
            val number = chapter.optString("chapter").removeSuffix(".00")
            if (number.isBlank()) continue

            val title = chapter.optString("title")
                .takeUnless { it.isBlank() || it == "null" }
                ?.trim()
            val releases = chapter.optJSONArray("releases") ?: continue

            for (releaseIndex in 0 until releases.length()) {
                val release = releases.optJSONObject(releaseIndex) ?: continue
                val releaseId = release.optString("id")
                if (releaseId.isBlank()) continue

                chapters.add(
                    SChapter.create().apply {
                        url = "$mangaUrl/$number#$releaseId"
                        name = buildString {
                            append(number)
                            if (!title.isNullOrBlank()) append(" - ").append(title)
                        }
                        chapter_number = number.toFloatOrNull() ?: -1f
                        date_upload = parseDate(release.optString("created_at"))
                    },
                )
            }
        }
        return chapters.sortedByDescending { it.chapter_number }
    }

    private fun JSONObject.isNovel(): Boolean =
        optJSONObject("seriesType")?.optString("title") == "رواية" ||
            optJSONObject("series_type")?.optString("title") == "رواية"

    private fun includeExclude(include: List<Any>, exclude: List<Any>): JSONObject =
        JSONObject().apply {
            put("include", JSONArray(include))
            put("exclude", JSONArray(exclude))
        }

    private fun parseDate(value: String): Long {
        if (value.isBlank() || value == "null") return 0L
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
        ApiWebView.get(url)?.let { JSONObject(it) } ?: throw checkRequired()

    private fun checkRequired() = Exception(
        "تعذر تحميل بيانات الموقع. أعد المحاولة.",
    )

    // ============================== URLs ==============================

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/series/${manga.url}"

    override fun getChapterUrl(chapter: SChapter): String {
        val path = chapter.url.substringBeforeLast("#")
        val release = chapter.url.substringAfterLast("#")
        return baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("reader")
            .addPathSegments(path)
            .addQueryParameter("release", release)
            .build()
            .toString()
    }

    override fun imageRequest(page: Page): Request {
        val imageUrl = page.imageUrl ?: page.url ?: throw Exception("Missing image URL")
        val chapterUrl = page.url
        val url = DilarCookies.lookup(chapterUrl, imageUrl)
            ?: freshPages(chapterUrl)?.get(imageUrl)
            ?: imageUrl
        val referer = chapterUrl?.takeIf { it.startsWith("http") } ?: "$baseUrl/"
        val builder = headers.newBuilder()
            .set("Referer", referer)
            .set("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
            .set("Sec-Fetch-Dest", "empty")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Site", "same-origin")
        DilarCookies.imageCookie?.takeIf { it.isNotBlank() }?.let {
            builder.set("Cookie", it)
        }
        return GET(url, builder.build())
    }

    private companion object {
        const val NOVEL_TYPE = "99"

        // Mirrors https://dilar.tube/api/categories; fetched once and kept here so the
        // filter screen never needs the network.
        val CATEGORY_GROUPS = listOf(
            "أسلوب" to listOf(
                "ويبتون" to "62",
                "مانهوا" to "7",
                "مانجا" to "67",
                "مانها" to "43",
                "كوميك" to "20",
            ),
            "جمهور" to listOf(
                "جوسي" to "60",
                "شوجو" to "47",
                "فنون قتال" to "8",
                "أكشن" to "6",
                "شونين" to "63",
                "سينين" to "24",
                "راشد" to "89",
            ),
            "تصنيف" to listOf(
                "خارق" to "69",
                "فنون قتالية" to "55",
                "وحوش" to "34",
                "رعب" to "25",
                "رومانسي" to "1",
                "دراما" to "4",
                "فانتازيا" to "73",
                "كوميدي" to "9",
                "خيال" to "14",
                "تاريخي" to "42",
                "الحياة اليومية" to "66",
                "عائلي" to "90",
                "دماء" to "76",
                "ايسياكي" to "94",
                "شياطين" to "91",
                "تراجيدي" to "85",
                "رواية عربية" to "75",
                "خيال علمي" to "38",
                "اساطير" to "88",
                "لعبة" to "77",
                "حريم" to "15",
                "ون شوت" to "68",
                "تحقيق" to "61",
                "مصاص دماء" to "74",
                "حريم عكسي" to "78",
                "حربي" to "51",
                "جندر بندر" to "93",
                "رياضة" to "84",
                "تحقيقات" to "32",
                "طبخ" to "86",
                "آلهة" to "92",
                "إيتشي" to "36",
                "آليات" to "37",
                "الحياة المدرسية" to "59",
                "غموض" to "26",
                "مغامرات" to "53",
                "سحر" to "18",
                "حديث" to "81",
                "قوى خارقة" to "46",
                "إثارة" to "22",
                "نفسي" to "29",
                "مأساة" to "64",
                "قتال" to "82",
                "عالم مختلف" to "30",
                "زمنكاني" to "11",
            ),
        )

        val DATE_PATTERNS = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
        )
    }
}
