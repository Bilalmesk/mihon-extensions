package eu.kanade.tachiyomi.extension.ar.dilar

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Pure URL helpers shared by the source and the API client. The stored manga URL is
 * `{seriesId}/{title...}` and the stored chapter URL is
 * `{mangaUrl}/{number}#{releaseId}`; these helpers translate them to the site's
 * browser URLs without losing a slash inside a series title.
 */
internal object DilarUrls {
    fun manga(baseUrl: String, mangaUrl: String): String =
        baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("series")
            .addPathSegments(mangaUrl)
            .build()
            .toString()

    fun chapter(baseUrl: String, chapterUrl: String): String {
        val path = chapterUrl.substringBeforeLast("#")
        val release = chapterUrl.substringAfterLast("#")
        return baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("reader")
            .addPathSegments(path)
            .addQueryParameter("release", release)
            .build()
            .toString()
    }

    fun seriesId(mangaUrl: String): String = mangaUrl.substringBefore("/")

    fun releaseId(readerUrl: String): String? =
        readerUrl.toHttpUrlOrNull()?.queryParameter("release")
}
