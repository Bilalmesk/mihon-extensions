package eu.kanade.tachiyomi.extension.ar.dilar

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DilarParserTest {
    private val parser = DilarParser({ TestManga() }, { TestChapter() })
    private val base = "https://dilar.tube"

    @Test
    fun `parses rankings and skips novels`() {
        val root = JSONObject(
            """{"topSeries":[
              {"id":"14105","title":"Violet Love Triangle","cover":"xxlarge-1.webp","summary":"ملخص","translation_status":"ongoing","seriesType":{"title":"مانهوا"},"categories":[{"name":"دراما"}],"staff":[{"name":"كاتب","Staff":{"role":"Author"}},{"name":"رسام","Staff":{"role":"Artist"}}]},
              {"id":"95","title":"رواية","seriesType":{"title":"رواية"}}
            ]}""",
        )
        val page = parser.parseRankings(root, base)
        assertEquals(1, page.mangas.size)
        assertFalse(page.hasNextPage)
        val manga = page.mangas.single()
        assertEquals("14105/Violet Love Triangle", manga.url)
        assertEquals("https://dilar.tube/uploads/manga/cover/14105/large_xxlarge-1.webp", manga.thumbnail_url)
        assertEquals("كاتب", manga.author)
        assertEquals("رسام", manga.artist)
        assertEquals("دراما", manga.genre)
        assertEquals(SManga.ONGOING, manga.status)
    }

    @Test
    fun `keeps a slash in a series title and extracts the id`() {
        val root = JSONObject(
            """{"currentPage":1,"totalPages":3,"series":[{"id":"6187","title":"A/B","cover":"img_2172.webp"}]}""",
        )
        val page = parser.parseSeriesPage(root, 1, base)
        assertTrue(page.hasNextPage)
        assertEquals("6187/A/B", page.mangas.single().url)
        assertEquals("6187", DilarUrls.seriesId(page.mangas.single().url))
    }

    @Test
    fun `parses search pagination`() {
        val root = JSONObject(
            """{"page":2,"perPage":24,"total":100,"totalPages":5,"rows":[{"id":"14169","title":"T","cover":"img.webp"}]}""",
        )
        val page = parser.parseSearch(root, 2, base)
        assertTrue(page.hasNextPage)
        assertEquals("14169/T", page.mangas.single().url)
        assertFalse(parser.parseSearch(root.put("page", 5), 5, base).hasNextPage)
    }

    @Test
    fun `filters novels from series and search listings`() {
        val series = JSONObject(
            """{"currentPage":1,"totalPages":2,"series":[
              {"id":"1","title":"Manga","cover":"a.webp","seriesType":{"title":"مانهوا"}},
              {"id":"2","title":"رواية","cover":"b.webp","seriesType":{"title":"رواية"}},
              {"id":"3","title":"رواية ثانية","cover":"c.webp","series_type":{"title":"رواية"}}
            ]}""",
        )
        val latest = parser.parseSeriesPage(series, 1, base)
        assertEquals(1, latest.mangas.size)
        assertTrue(latest.mangas.none { it.title == "رواية" || it.title == "رواية ثانية" })

        val search = JSONObject(
            """{"page":1,"perPage":24,"total":3,"totalPages":1,"rows":[
              {"id":"1","title":"Manga","cover":"a.webp","seriesType":{"title":"مانهوا"}},
              {"id":"2","title":"رواية","cover":"b.webp","seriesType":{"title":"رواية"}},
              {"id":"3","title":"رواية ثانية","cover":"c.webp","series_type":{"title":"رواية"}}
            ]}""",
        )
        val results = parser.parseSearch(search, 1, base)
        assertEquals(1, results.mangas.size)
        assertTrue(results.mangas.none { it.title == "رواية" || it.title == "رواية ثانية" })
    }

    @Test
    fun `parses chapters, hides app-only releases, and sorts descending`() {
        val root = JSONObject(
            """{"chapters":[
              {"chapter":"63.00","title":"","app_only":false,"releases":[
                {"id":"20176","created_at":"2023-08-05T04:52:56.000Z","app_only":false,"app_only_until":null,"has_rev_link":false},
                {"id":"999","created_at":"2023-08-05T04:52:56.000Z","app_only":true,"app_only_until":null,"has_rev_link":false},
                {"id":"998","created_at":"2023-08-05T04:52:56.000Z","app_only":true,"app_only_until":"2020-01-01T00:00:00.000Z","has_rev_link":false},
                {"id":"997","created_at":"2023-08-05T04:52:56.000Z","app_only":false,"app_only_until":null,"has_rev_link":true}
              ]},
              {"chapter":"62.00","title":"عنوان","app_only":true,"app_only_until":null,"releases":[{"id":"20175","created_at":"2023-08-05T04:52:56.000Z","app_only":false,"app_only_until":null,"has_rev_link":false}]},
              {"chapter":"61.00","title":"","app_only":true,"app_only_until":"2020-01-01T00:00:00.000Z","releases":[{"id":"20174","created_at":"2023-08-05T04:52:56.000Z","app_only":false,"app_only_until":null,"has_rev_link":false}]}
            ]}""",
        )
        val chapters = parser.parseChapters(root, "471/Title", 1691211176000L)
        assertEquals(3, chapters.size)
        assertEquals("471/Title/63#20176", chapters[0].url)
        assertEquals(63f, chapters[0].chapter_number)
        assertEquals("63", chapters[0].name)
        assertEquals(1691211176000L, chapters[0].date_upload)
        assertEquals("471/Title/63#998", chapters[1].url)
        assertEquals("471/Title/61#20174", chapters[2].url)
        assertEquals("61", chapters[2].name)
    }

    @Test
    fun `hides app-only releases with malformed or unknown unlock dates`() {
        val root = JSONObject(
            """{"chapters":[
              {"chapter":"70.00","title":"","app_only":false,"releases":[
                {"id":"1","created_at":"2023-08-05T04:52:56.000Z","app_only":true,"app_only_until":"not-a-date","has_rev_link":false},
                {"id":"2","created_at":"2023-08-05T04:52:56.000Z","app_only":true,"app_only_until":"2027/01/01","has_rev_link":false},
                {"id":"3","created_at":"2023-08-05T04:52:56.000Z","app_only":true,"app_only_until":"2020-01-01T00:00:00.000Z","has_rev_link":false},
                {"id":"4","created_at":"2023-08-05T04:52:56.000Z","app_only":true,"app_only_until":"2030-01-01T00:00:00.000Z","has_rev_link":false}
              ]}
            ]}""",
        )
        val chapters = parser.parseChapters(root, "471/Title", 1691211176000L)
        assertEquals(1, chapters.size)
        assertEquals("471/Title/70#3", chapters.single().url)
    }

    @Test
    fun `keeps the 1_6_2 number format and chapter title`() {
        val root = JSONObject(
            """{"chapters":[
              {"chapter":"12.00","title":"عنوان","app_only":false,"releases":[
                {"id":"77","created_at":"2023-08-05T04:52:56.000Z","app_only":false,"app_only_until":null,"has_rev_link":false}
              ]}
            ]}""",
        )
        val chapters = parser.parseChapters(root, "471/A/B", 1691211176000L)
        assertEquals("471/A/B/12#77", chapters.single().url)
        assertEquals("12 - عنوان", chapters.single().name)
        assertEquals(12f, chapters.single().chapter_number)
    }

    @Test
    fun `sorts pages by order and prefers usable webp pages`() {
        val sorted = parser.parsePages(
            JSONObject(
                """{"storage_key":"233/168-test","pages":[{"url":"2.webp","order":1},{"url":"1.webp","order":0}],"webp_pages":[]}""",
            ),
        )
        assertEquals(listOf("1.webp", "2.webp"), sorted.pages.map { it.url })

        val webp = parser.parsePages(
            JSONObject(
                """{"storage_key":"233/x","pages":[{"url":"1.jpg","order":0}],"webp_pages":[{"url":"1.webp","order":0}]}""",
            ),
        )
        assertEquals("1.webp", webp.pages.single().url)
    }

    @Test
    fun `rejects null storage keys, blank page urls, and empty page lists`() {
        val expected = "صيغة صفحات هذا الفصل غير مدعومة."
        val cases = listOf(
            """{"storage_key":null,"pages":[{"url":"1.webp"}]}""",
            """{"storage_key":"null","pages":[{"url":"1.webp"}]}""",
            """{"storage_key":"x","pages":[{"url":""}]}""",
            """{"storage_key":"x","pages":[]}""",
        )
        for (payload in cases) {
            val error = assertFailsWith<DilarException> { parser.parsePages(JSONObject(payload)) }
            assertEquals(expected, error.message)
        }
    }

    @Test
    fun `rejects unsupported page formats`() {
        assertFailsWith<DilarException> {
            parser.parsePages(JSONObject("""{"storage_key":"x","pages":[{"url":"1.webp","s2":"abc"}]}"""))
        }
        assertFailsWith<DilarException> {
            parser.parsePages(JSONObject("""{"storage_key":"x","pages":[{"url":"1.webp","dir":"lq"}]}"""))
        }
        assertFailsWith<DilarException> {
            parser.parsePages(JSONObject("""{"pages":[{"url":"1.webp"}]}"""))
        }
    }

    @Test
    fun `parses the site date format`() {
        assertEquals(1691211176000L, parser.parseDate("2023-08-05T04:52:56.000Z"))
        assertEquals(0L, parser.parseDate(""))
        assertEquals(0L, parser.parseDate("not a date"))
    }

    private class TestManga : SManga {
        override var url = ""
        override var title = ""
        override var thumbnail_url: String? = null
        override var artist: String? = null
        override var author: String? = null
        override var status = 0
        override var description: String? = null
        override var genre: String? = null
        override var update_strategy = UpdateStrategy.ALWAYS_UPDATE
        override var memo = JsonObject(emptyMap())
        override var initialized = false
    }

    private class TestChapter : SChapter {
        override var url = ""
        override var name = ""
        override var chapter_number = -1f
        override var scanlator: String? = null
        override var date_upload = 0L
        override var memo = JsonObject(emptyMap())
    }
}
