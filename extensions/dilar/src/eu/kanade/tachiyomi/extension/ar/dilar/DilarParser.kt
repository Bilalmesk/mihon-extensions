package eu.kanade.tachiyomi.extension.ar.dilar

import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import org.json.JSONArray
import org.json.JSONObject
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal data class DilarPage(val url: String, val order: Int)

internal data class PageAssets(val storageKey: String, val pages: List<DilarPage>)

internal class DilarException(
    message: String,
    val httpCode: Int? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Pure JSON parsers for the native Dilar client. Kept free of Android APIs so the
 * mapping from API payloads to extension models can be unit-tested on the JVM.
 *
 * The model factories are injectable because `SManga.create()`/`SChapter.create()`
 * are stubs in the compileOnly extensions-lib jar and throw in JVM tests.
 */
internal class DilarParser(
    private val mangaFactory: () -> SManga = { SManga.create() },
    private val chapterFactory: () -> SChapter = { SChapter.create() },
) {
    fun toSManga(item: JSONObject, baseUrl: String): SManga {
        val id = item.optString("id")
        val title = item.optString("title")
        return mangaFactory().apply {
            url = "$id/$title"
            this.title = title
            thumbnail_url = coverUrl(baseUrl, id, item.optString("cover"))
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

    fun parseRankings(root: JSONObject, baseUrl: String): MangasPage {
        val array = root.optJSONArray("topSeries") ?: JSONArray()
        val mangas = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                if (isNovel(item)) continue
                add(toSManga(item, baseUrl))
            }
        }
        return MangasPage(mangas, false)
    }

    fun parseSeriesPage(root: JSONObject, page: Int, baseUrl: String): MangasPage {
        val mangas = root.items("series", baseUrl)
        val current = root.optInt("currentPage", page)
        val total = root.optInt("totalPages", page)
        return MangasPage(mangas, current < total)
    }

    fun parseSearch(root: JSONObject, page: Int, baseUrl: String): MangasPage {
        val mangas = root.items("rows", baseUrl)
        val current = root.optInt("page", page)
        val totalPages = root.optInt("totalPages", 0)
        val hasNextPage = if (totalPages > 0) {
            current < totalPages
        } else {
            val total = root.optInt("total", 0)
            val perPage = root.optInt("perPage", 24)
            total > current * perPage
        }
        return MangasPage(mangas, hasNextPage)
    }

    fun parseChapters(root: JSONObject, mangaUrl: String, now: Long): List<SChapter> {
        val chapters = root.optJSONArray("chapters") ?: JSONArray()
        val result = mutableListOf<SChapter>()
        for (index in 0 until chapters.length()) {
            val chapterization = chapters.optJSONObject(index) ?: continue
            if (isAppOnlyHidden(chapterization, now)) continue

            val number = chapterization.optString("chapter").removeSuffix(".00")
            if (number.isBlank()) continue

            val title = chapterization.optString("title")
                .takeUnless { it.isBlank() || it == "null" }
                ?.trim()
            val releases = chapterization.optJSONArray("releases") ?: continue

            for (releaseIndex in 0 until releases.length()) {
                val release = releases.optJSONObject(releaseIndex) ?: continue
                if (release.optBoolean("has_rev_link", false)) continue
                if (isAppOnlyHidden(release, now)) continue

                val releaseId = release.optString("id")
                if (releaseId.isBlank()) continue

                result += chapterFactory().apply {
                    url = "$mangaUrl/$number#$releaseId"
                    name = buildString {
                        append(number)
                        if (!title.isNullOrBlank()) append(" - ").append(title)
                    }
                    chapter_number = number.toFloatOrNull() ?: -1f
                    date_upload = parseDate(release.optString("created_at"))
                }
            }
        }
        return result.sortedByDescending { it.chapter_number }
    }

    fun parsePages(root: JSONObject): PageAssets {
        val storageKey = root.optString("storage_key")
        if (storageKey.isBlank() || storageKey == "null") {
            throw DilarException(UNSUPPORTED_PAGES)
        }

        val pages = root.optJSONArray("pages") ?: JSONArray()
        val webpPages = root.optJSONArray("webp_pages")
        val source = if (webpPages != null && webpPages.length() > 0 && webpPages.length() == pages.length()) {
            webpPages
        } else {
            pages
        }

        val parsed = mutableListOf<DilarPage>()
        for (index in 0 until source.length()) {
            val page = source.optJSONObject(index) ?: throw DilarException(UNSUPPORTED_PAGES)
            if (page.hasNonNull("s2") || page.hasNonNull("fw")) {
                throw DilarException(UNSUPPORTED_PAGES)
            }
            if (page.hasNonNull("dir") && page.optString("dir") != "hq") {
                throw DilarException(UNSUPPORTED_PAGES)
            }
            val url = page.optString("url")
            if (url.isBlank()) throw DilarException(UNSUPPORTED_PAGES)
            val order = if (page.hasNonNull("order")) page.optInt("order", index) else index
            parsed += DilarPage(url, order)
        }
        if (parsed.isEmpty()) throw DilarException(UNSUPPORTED_PAGES)
        return PageAssets(storageKey, parsed.sortedBy { it.order })
    }

    fun parseDate(value: String): Long {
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

    fun isNovel(item: JSONObject): Boolean =
        item.optJSONObject("seriesType")?.optString("title") == "رواية" ||
            item.optJSONObject("series_type")?.optString("title") == "رواية"

    fun coverUrl(baseUrl: String, seriesId: String, cover: String): String? {
        if (cover.isBlank() || cover == "null") return null
        return "$baseUrl/uploads/manga/cover/$seriesId/large_${cover.substringBeforeLast(".")}.webp"
    }

    /**
     * True when the chapterization/release is app-only and either its unlock date is
     * absent, JSON-null, the literal string "null", blank, unparseable, or still in
     * the future.
     */
    private fun isAppOnlyHidden(item: JSONObject, now: Long): Boolean {
        if (!item.optBoolean("app_only", false)) return false
        val until = item.optString("app_only_until").trim()
        if (until.isEmpty() || until == "null") return true
        val unlockAt = parseDateOrNull(until) ?: return true
        return unlockAt > now
    }

    /**
     * Strict, full-string date parse used only for the app-only unlock date, so a
     * date the extension cannot understand fails closed (hidden) instead of open.
     */
    private fun parseDateOrNull(value: String): Long? {
        for (pattern in DATE_PATTERNS) {
            try {
                val format = SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val position = ParsePosition(0)
                val parsed = format.parse(value, position)
                if (parsed != null && position.index == value.length) return parsed.time
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun JSONObject.items(key: String, baseUrl: String): List<SManga> {
        val array = optJSONArray(key) ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                if (isNovel(item)) continue
                add(toSManga(item, baseUrl))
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

    private fun JSONObject.hasNonNull(key: String): Boolean = has(key) && !isNull(key)

    private companion object {
        const val UNSUPPORTED_PAGES = "صيغة صفحات هذا الفصل غير مدعومة."

        val DATE_PATTERNS = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
        )
    }
}
