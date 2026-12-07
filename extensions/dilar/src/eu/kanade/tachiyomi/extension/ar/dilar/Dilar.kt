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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

class Dilar : HttpSource() {

    override val name = "Dilar"
    override val baseUrl = "https://dilar.tube"
    override val lang = "ar"
    override val supportsLatest = true

    // Matches the source id used by the official Keiyoushi build.
    override val versionId = 2

    private val parser = DilarParser()
    private val api by lazy { DilarClient(OkHttpDilarApi(client, baseUrl), baseUrl) }

    override fun headersBuilder(): Headers.Builder = api.apiHeaders().newBuilder()

    override suspend fun getPopularManga(page: Int): MangasPage = withContext(Dispatchers.IO) {
        parser.parseRankings(api.getJson("/api/rankings"), baseUrl)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = withContext(Dispatchers.IO) {
        parser.parseSeriesPage(api.getJson("/api/series?page=$page"), page, baseUrl)
    }

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
        withContext(Dispatchers.IO) {
            parser.parseSearch(api.postJson("/api/search/filter", searchBody(page, query, filters)), page, baseUrl)
        }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = withContext(Dispatchers.IO) {
        if (!fetchDetails && !fetchChapters) return@withContext SMangaUpdate(manga, chapters)
        val id = DilarUrls.seriesId(manga.url)
        val updatedManga = if (fetchDetails) parser.toSManga(api.getJson("/api/series/$id"), baseUrl) else manga
        val updatedChapters = if (fetchChapters) {
            parser.parseChapters(api.getJson("/api/series/$id/chapters"), updatedManga.url, System.currentTimeMillis())
        } else {
            chapters
        }
        SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val releaseId = chapter.url.substringAfterLast("#")
        val readerUrl = DilarUrls.chapter(baseUrl, chapter.url)
        val cached = api.openChapter(releaseId, readerUrl)
        api.markViewed(releaseId)
        cached.pages.mapIndexed { index, page ->
            Page(index, url = cached.readerUrl, imageUrl = page.url)
        }
    }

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

    private fun searchBody(page: Int, query: String, filters: FilterList): JSONObject {
        val type = filters.filterIsInstance<TypeFilter>().firstOrNull()
        val categories = filters.filterIsInstance<CategoryFilter>()
        return JSONObject().apply {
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
    }

    private fun includeExclude(include: List<Any>, exclude: List<Any>): JSONObject =
        JSONObject().apply {
            put("include", JSONArray(include))
            put("exclude", JSONArray(exclude))
        }

    // ============================== URLs ==============================

    override fun getMangaUrl(manga: SManga): String = DilarUrls.manga(baseUrl, manga.url)

    override fun getChapterUrl(chapter: SChapter): String = DilarUrls.chapter(baseUrl, chapter.url)

    override fun imageRequest(page: Page): Request {
        val readerUrl = page.url
        val imagePath = page.imageUrl ?: throw DilarException("تعذر تحميل الصفحة. أعد المحاولة.")
        return GET(api.freshImageUrl(readerUrl, imagePath), api.imageHeaders(readerUrl))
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
    }
}
