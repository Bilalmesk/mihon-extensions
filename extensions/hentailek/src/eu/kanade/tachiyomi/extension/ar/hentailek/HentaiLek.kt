package eu.kanade.tachiyomi.extension.ar.hentailek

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
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.GregorianCalendar
import java.util.TimeZone

class HentaiLek : HttpSource() {

    override val name = "HentaiLek"
    override val baseUrl = "https://hentailek.com"
    override val lang = "ar"
    override val supportsLatest = true

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
        .add("Referer", "$baseUrl/")

    private val imageHeaders: Headers by lazy {
        headers.newBuilder()
            .add("Referer", "$baseUrl/")
            .build()
    }

    override fun getFilterList(): FilterList = FilterList()

    override suspend fun getPopularManga(page: Int): MangasPage {
        return parseMangaList(getDocument("$baseUrl/library?sort=popular&page=$page"), page)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        return parseMangaList(getDocument("$baseUrl/library?sort=latest&page=$page"), page)
    }

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) return getPopularManga(page)
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = getDocument("$baseUrl/search?q=$encoded&query=$encoded&page=$page")
        return parseMangaList(doc, page)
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

        val doc = getDocument(baseUrl + manga.url)
        val updatedManga = if (fetchDetails) parseMangaDetails(doc, manga) else manga
        val updatedChapters = if (fetchChapters) parseChapters(doc) else chapters
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val doc = getDocument(baseUrl + chapter.url)
        val boxes = doc.select("div.reader-page")
        val ordered = if (boxes.isNotEmpty()) {
            boxes.sortedBy { it.attr("data-page").toIntOrNull() ?: Int.MAX_VALUE }
        } else {
            boxes
        }

        val pages = mutableListOf<Page>()
        for (box in ordered) {
            val img = box.selectFirst("img") ?: continue
            val url = imageUrl(img)
            if (url.isBlank() || url.contains("/cover")) continue
            pages.add(Page(pages.size, url, url))
        }

        if (pages.isEmpty()) {
            for (img in doc.select("img")) {
                val url = imageUrl(img)
                if (url.contains("/manga/") && url.contains("/ch-")) {
                    pages.add(Page(pages.size, url, url))
                }
            }
        }

        if (pages.isEmpty()) throw Exception("No pages found for this chapter")
        return pages
    }

    override fun imageRequest(page: Page): Request {
        val url = page.imageUrl ?: page.url
        return GET(url, imageHeaders)
    }

    override fun getMangaUrl(manga: SManga): String = baseUrl + manga.url

    override fun getChapterUrl(chapter: SChapter): String = baseUrl + chapter.url

    private suspend fun getDocument(url: String): Document {
        return client.newCall(GET(url, headers)).await().use { response ->
            if (!response.isSuccessful) {
                throw Exception("HTTP ${response.code} for $url")
            }
            Jsoup.parse(response.body.string(), baseUrl)
        }
    }

    private fun parseMangaList(doc: Document, page: Int): MangasPage {
        val mangas = LinkedHashMap<String, SManga>()

        for (anchor in doc.select("a[href]")) {
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            if (!href.contains("/manga/") || href.contains("/chapter-")) continue

            val title = anchor.selectFirst("h3")?.text()?.trim().orEmpty()
                .ifBlank { anchor.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
            if (title.isBlank()) continue

            val path = href.substringAfter(baseUrl)
            if (!path.startsWith("/manga/")) continue
            if (mangas.containsKey(path)) continue

            val cover = anchor.selectFirst("img")?.let { imageUrl(it) }.orEmpty()
            mangas[path] = SManga.create().apply {
                this.url = path
                this.title = title
                thumbnail_url = cover
                initialized = false
            }
        }

        return MangasPage(mangas.values.toList(), hasNextPage(doc, page))
    }

    private fun parseMangaDetails(doc: Document, manga: SManga): SManga {
        val title = doc.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { manga.title }
        val cover = metaContent(doc, "og:image").ifBlank {
            doc.select("img").firstOrNull { it.attr("src").contains("cover") }
                ?.let { imageUrl(it) }
                .orEmpty()
        }
        val author = metaValue(doc, "المؤلّف").ifBlank { metaValue(doc, "المؤلف") }
        val artist = metaValue(doc, "الرسّام").ifBlank { metaValue(doc, "الرسام") }
        val description = metaContent(doc, "description").ifBlank {
            metaContent(doc, "og:description")
        }

        return SManga.create().apply {
            this.url = manga.url
            this.title = title
            thumbnail_url = cover
            this.author = author
            this.artist = artist
            this.description = description
            genre = parseGenres(doc)
            status = parseStatus(metaValue(doc, "الحالة"))
            initialized = true
        }
    }

    private fun parseChapters(doc: Document): List<SChapter> {
        val chapters = LinkedHashMap<String, SChapter>()

        for (anchor in doc.select("a[data-chapter-number]")) {
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            if (href.isBlank() || !href.contains("/manga/")) continue

            val path = href.substringAfter(baseUrl)
            if (chapters.containsKey(path)) continue

            val numberText = anchor.attr("data-chapter-number").trim()
            if (numberText.isBlank()) continue

            chapters[path] = SChapter.create().apply {
                this.url = path
                this.name = "الفصل $numberText"
                chapter_number = numberText.toFloatOrNull() ?: -1f
                date_upload = parseArabicDate(anchor.text())
            }
        }

        return chapters.values.sortedByDescending { it.chapter_number }
    }

    private fun parseGenres(doc: Document): String {
        for (script in doc.select("script")) {
            if (script.attr("type") != "application/ld+json") continue
            val root = runCatching { JSONObject(script.data()) }.getOrNull() ?: continue
            val genres = root.optJSONArray("genre") ?: continue
            val names = (0 until genres.length()).mapNotNull {
                genres.optString(it).trim().takeIf(String::isNotBlank)
            }
            if (names.isNotEmpty()) return names.distinct().joinToString(", ")
        }

        return doc.select("div.mt-3.flex.flex-wrap a[href*=/genres/]")
            .mapNotNull { it.text().trim().takeIf(String::isNotBlank) }
            .distinct()
            .joinToString(", ")
    }

    private fun metaContent(doc: Document, key: String): String {
        for (meta in doc.select("meta")) {
            if (meta.attr("property") == key || meta.attr("name") == key) {
                return meta.attr("content").trim()
            }
        }
        return ""
    }

    private fun metaValue(doc: Document, label: String): String {
        for (dt in doc.select("dt")) {
            if (dt.text().trim() == label) {
                return dt.nextElementSibling()?.text()?.trim().orEmpty()
            }
        }
        return ""
    }

    private fun parseStatus(value: String): Int {
        return when {
            value.contains("مكتمل") -> SManga.COMPLETED
            value.contains("مستمر") -> SManga.ONGOING
            value.contains("متوق") -> SManga.ON_HIATUS
            else -> SManga.UNKNOWN
        }
    }

    private fun hasNextPage(doc: Document, page: Int): Boolean {
        val nextPage = page + 1
        return doc.select("a[href]").any {
            it.attr("href").contains("page=$nextPage")
        }
    }

    private fun imageUrl(img: Element): String {
        return img.absUrl("src").ifBlank { img.attr("src") }
            .ifBlank { img.absUrl("data-src") }
            .ifBlank { img.attr("data-src") }
    }

    private fun parseArabicDate(value: String): Long {
        val match = Regex("""(\d{1,2})\s+(\p{L}+)\s+(\d{4})""").find(value) ?: return 0L
        val month = arabicMonths[match.groupValues[2]] ?: return 0L
        return GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(match.groupValues[3].toInt(), month, match.groupValues[1].toInt())
        }.timeInMillis
    }

    private companion object {
        val arabicMonths = mapOf(
            "يناير" to 0,
            "فبراير" to 1,
            "مارس" to 2,
            "أبريل" to 3,
            "ابريل" to 3,
            "مايو" to 4,
            "يونيو" to 5,
            "يونيه" to 5,
            "يوليو" to 6,
            "يوليه" to 6,
            "أغسطس" to 7,
            "اغسطس" to 7,
            "سبتمبر" to 8,
            "أكتوبر" to 9,
            "اكتوبر" to 9,
            "نوفمبر" to 10,
            "ديسمبر" to 11,
        )
    }
}
