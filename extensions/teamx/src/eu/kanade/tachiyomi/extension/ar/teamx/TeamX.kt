package eu.kanade.tachiyomi.extension.ar.teamx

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
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.concurrent.TimeUnit

class TeamX : HttpSource() {

    override val name = "Team X"
    override val baseUrl = "https://olympustaff.com"
    override val lang = "ar"
    override val supportsLatest = true

    override val client: OkHttpClient by lazy {
        network.client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var cachedFilters: FilterData? = null

    private val seenLatestUrls = mutableSetOf<String>()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("User-Agent", USER_AGENT)
        .add("Referer", "$baseUrl/")

    // ============================== Popular ==============================

    override suspend fun getPopularManga(page: Int): MangasPage {
        val document = getDocument("$baseUrl/series?page=$page")
        return parsePopular(document, page)
    }

    private fun parsePopular(document: Document, page: Int): MangasPage {
        val mangas = document.select("div.listupd div.bsx").mapNotNull { element ->
            val anchor = element.selectFirst("a[href]") ?: return@mapNotNull null

            SManga.create().apply {
                title = anchor.attr("title").trim()
                    .ifBlank { anchor.selectFirst("h3")?.text()?.trim().orEmpty() }
                if (title.isBlank()) return@mapNotNull null

                url = anchor.absUrl("href").removePrefix(baseUrl)
                thumbnail_url = element.selectFirst("img")?.let {
                    it.absUrl("data-src").ifBlank { it.absUrl("src") }
                }
            }
        }

        return MangasPage(mangas, hasNextPage(document, page))
    }

    // ============================== Latest ==============================

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        if (page == 1) seenLatestUrls.clear()

        val document = getDocument(if (page > 1) "$baseUrl/?page=$page" else "$baseUrl/")
        val mangas = document.select("div.last-chapter div.box").mapNotNull { element ->
            val link = element.selectFirst("div.info a[href]") ?: return@mapNotNull null
            val title = link.selectFirst("h3")?.text()?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null

            SManga.create().apply {
                this.title = title
                url = link.absUrl("href").removePrefix(baseUrl)
                thumbnail_url = element.selectFirst("div.imgu img")
                    ?.absUrl("src")
                    ?.replace("thumbnail_", "")
            }
        }.distinctBy { it.url }.filter { seenLatestUrls.add(it.url) }

        return MangasPage(mangas, hasNextPage(document, page))
    }

    // ============================== Search ==============================

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        val builder = if (query.isNotBlank()) {
            "$baseUrl/search".toHttpUrl().newBuilder()
                .addQueryParameter("keyword", query.trim())
        } else {
            "$baseUrl/series".toHttpUrl().newBuilder()
        }
        builder.addQueryParameter("page", page.toString())

        if (query.isBlank()) {
            filters.filterIsInstance<UrlFilter>().forEach { it.addTo(builder) }
        }

        val document = getDocument(builder.build().toString())
        return if (query.isNotBlank()) parseSearch(document) else parsePopular(document, page)
    }

    private fun parseSearch(document: Document): MangasPage {
        val mangas = document.select("div.tx-grid a.tx-card").mapNotNull { anchor ->
            val title = anchor.selectFirst("h3")?.text()?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null

            SManga.create().apply {
                this.title = title
                url = anchor.absUrl("href").removePrefix(baseUrl)
                thumbnail_url = anchor.selectFirst("img")?.absUrl("src")?.replace("thumbnail_", "")
            }
        }

        val hasNext = document.selectFirst(".tx-pager > a.tx-pager-btn:last-child") != null
        return MangasPage(mangas, hasNext)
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

        val document = getDocument(baseUrl + manga.url)
        val updatedManga = if (fetchDetails) parseDetails(document, manga) else manga
        val updatedChapters = if (fetchChapters) parseChapters(document, manga.url) else chapters
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun parseDetails(document: Document, manga: SManga): SManga = manga.apply {
        title = document.selectFirst("div.author-info-title h1")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() } ?: title

        description = document.selectFirst("div.review-content p")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("div.review-content")?.text()?.trim()

        genre = document.select("div.review-author-info a")
            .joinToString(", ") { it.text().trim() }
            .ifBlank { genre.orEmpty() }

        thumbnail_url = document.selectFirst("div.text-right img")?.absUrl("src") ?: thumbnail_url

        status = document.selectFirst(".full-list-info > small:first-child:contains(الحالة) + small")
            ?.text()
            ?.toStatus()
            ?: status

        author = document.selectFirst(".full-list-info > small:first-child:contains(الرسام) + small")
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "غير معروف" }
            ?: author

        initialized = true
    }

    private suspend fun parseChapters(document: Document, mangaUrl: String): List<SChapter> {
        val chapters = parseChapterElements(document).toMutableList()
        val lastPage = document.select("ul.pagination a.page-link")
            .mapNotNull { it.text().toIntOrNull() }
            .maxOrNull() ?: 1

        for (page in 2..minOf(lastPage, MAX_CHAPTER_PAGES)) {
            chapters += parseChapterElements(getDocument("$baseUrl$mangaUrl?page=$page"))
        }

        return chapters.distinctBy { it.url }
    }

    private fun parseChapterElements(document: Document): List<SChapter> =
        document.select("div.chapter-card").mapNotNull { element ->
            if (element.selectFirst("span.locked") != null) return@mapNotNull null
            val anchor = element.selectFirst("a[href]") ?: return@mapNotNull null

            val chapterNumber = element.attr("data-number").trim()
            val chapterTitle = element.selectFirst("div.chapter-info div.chapter-title")
                ?.text()
                ?.trim()

            SChapter.create().apply {
                url = anchor.absUrl("href").removePrefix(baseUrl)
                name = buildString {
                    append("الفصل ").append(chapterNumber.ifBlank { "?" })
                    if (!chapterTitle.isNullOrBlank() &&
                        chapterTitle != chapterNumber &&
                        chapterTitle != "الفصل $chapterNumber" &&
                        chapterTitle != "الفصل رقم $chapterNumber"
                    ) {
                        append(" - ").append(chapterTitle)
                    }
                    append("\u200F")
                }
                date_upload = element.attr("data-date").toLongOrNull()?.times(1000) ?: 0L
            }
        }

    // ============================== Pages ==============================

    override suspend fun getPageList(chapter: SChapter): List<Page> =
        getDocument(baseUrl + chapter.url)
            .select(
                "div.image_list canvas[data-src], " +
                    "div.image_list img[src], " +
                    "div.image_list img[data-src]",
            )
            .mapNotNull { element ->
                val url = if (element.hasAttr("src")) {
                    element.absUrl("src")
                } else {
                    element.absUrl("data-src")
                }
                url.takeIf { it.isNotBlank() }
            }
            .distinct()
            .mapIndexed { index, url -> Page(index, imageUrl = url) }
            .ifEmpty { throw Exception("No pages found for this chapter") }

    // ============================== Filters ==============================

    override fun getFilterList(): FilterList {
        val data = cachedFilters
            ?: runCatching { fetchFilters() }.getOrNull().also { cachedFilters = it }
            ?: return FilterList(Filter.Header("تعذر تحميل عوامل التصفية، أعد المحاولة لاحقاً."))

        return FilterList(
            Filter.Header("ملاحظة: تُهمل عوامل التصفية عند البحث بالاسم."),
            Filter.Separator(),
            SelectFilter("النوع", "type", data.types),
            SelectFilter("الحالة", "status", data.states),
            SelectFilter("التصنيف", "genre", data.genres),
        )
    }

    private fun fetchFilters(): FilterData {
        val document = getDocumentBlocking("$baseUrl/series")

        fun options(selector: String): List<Pair<String, String>> =
            listOf("الكل" to "") + document.select("$selector option").mapNotNull { option ->
                val value = option.attr("value").trim()
                val name = option.text().trim()
                if (value.isEmpty() || name.isEmpty()) null else name to value
            }

        return FilterData(
            types = options("#select_type"),
            states = options("#select_state"),
            genres = options("#select_genre"),
        )
    }

    private interface UrlFilter {
        fun addTo(builder: HttpUrl.Builder)
    }

    private class SelectFilter(
        name: String,
        private val key: String,
        private val options: List<Pair<String, String>>,
    ) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()),
        UrlFilter {
        override fun addTo(builder: HttpUrl.Builder) {
            val value = options[state].second
            if (value.isNotEmpty()) builder.addQueryParameter(key, value)
        }
    }

    private data class FilterData(
        val types: List<Pair<String, String>>,
        val states: List<Pair<String, String>>,
        val genres: List<Pair<String, String>>,
    )

    // ============================== Utilities ==============================

    private fun hasNextPage(document: Document, page: Int): Boolean {
        if (document.selectFirst("a[rel=next]") != null) return true
        val lastPage = document.select("ul.pagination a.page-link")
            .mapNotNull { it.text().toIntOrNull() }
            .maxOrNull()
        return lastPage != null && lastPage > page
    }

    private fun String.toStatus(): Int = when (trim()) {
        "مستمرة", "مستمر", "قادم قريبًا", "قادم قريبا" -> SManga.ONGOING
        "مكتمل", "مكتملة" -> SManga.COMPLETED
        "متوقف", "متروك" -> SManga.ON_HIATUS
        else -> SManga.UNKNOWN
    }

    private suspend fun getDocument(url: String): Document =
        client.newCall(GET(url, headers)).await().use { response ->
            if (!response.isSuccessful) throw Exception("HTTP ${response.code}")
            Jsoup.parse(response.body.string(), url)
        }

    private fun getDocumentBlocking(url: String): Document =
        client.newCall(GET(url, headers)).execute().use { response ->
            if (!response.isSuccessful) throw Exception("HTTP ${response.code}")
            Jsoup.parse(response.body.string(), url)
        }

    // ============================== URLs ==============================

    override fun getMangaUrl(manga: SManga): String = baseUrl + manga.url

    override fun getChapterUrl(chapter: SChapter): String = baseUrl + chapter.url

    private companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val MAX_CHAPTER_PAGES = 100
    }
}
