package eu.kanade.tachiyomi.extension.ar.dilar

import kotlin.test.Test
import kotlin.test.assertEquals

class DilarUrlsTest {
    @Test
    fun `builds reader url and encodes arabic`() {
        assertEquals(
            "https://dilar.tube/reader/471/Title/63?release=20176",
            DilarUrls.chapter("https://dilar.tube", "471/Title/63#20176"),
        )
        assertEquals(
            "https://dilar.tube/reader/471/%D8%B9%D8%A7%D9%84%D9%85/63?release=20176",
            DilarUrls.chapter("https://dilar.tube", "471/عالم/63#20176"),
        )
        assertEquals(
            "https://dilar.tube/reader/471/A/B/63?release=20176",
            DilarUrls.chapter("https://dilar.tube", "471/A/B/63#20176"),
        )
    }

    @Test
    fun `extracts ids`() {
        assertEquals("471", DilarUrls.seriesId("471/Title/With/Slash"))
        assertEquals(
            "20176",
            DilarUrls.releaseId("https://dilar.tube/reader/471/Title/63?release=20176"),
        )
    }

    @Test
    fun `builds manga url`() {
        assertEquals(
            "https://dilar.tube/series/471/Title",
            DilarUrls.manga("https://dilar.tube", "471/Title"),
        )
    }
}
