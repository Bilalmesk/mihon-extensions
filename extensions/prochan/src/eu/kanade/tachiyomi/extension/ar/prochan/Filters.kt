package eu.kanade.tachiyomi.extension.ar.prochan

import eu.kanade.tachiyomi.source.model.Filter

internal data class GenreDto(
    val en: String,
    val ar: String,
)

internal class GenreOption(genre: GenreDto) : Filter.TriState(genre.ar.ifBlank { genre.en }) {
    val value = genre.en
}

internal class GenreFilter(genres: List<GenreDto>) :
    Filter.Group<GenreOption>("التصنيفات", genres.map(::GenreOption)) {
    val included: List<String> get() = state.filter { it.isIncluded() }.map { it.value }
    val excluded: List<String> get() = state.filter { it.isExcluded() }.map { it.value }
}

// Used until the live category list arrives, so the filter sheet always
// contains every category the site had when this version was built.
internal val FALLBACK_GENRES = listOf(
    GenreDto("Action", "أكشن"),
    GenreDto("Adult", "للكبار"),
    GenreDto("Adventure", "مغامرة"),
    GenreDto("Comedy", "كوميديا"),
    GenreDto("Doujinshi", "الدوجينشي"),
    GenreDto("Drama", "دراما"),
    GenreDto("Ecchi", "إتشي"),
    GenreDto("Fantasy", "خيال"),
    GenreDto("Gender Bender", "تحوّل الجنس"),
    GenreDto("Harem", "حريم"),
    GenreDto("Hentai", "هنتاي"),
    GenreDto("Historical", "تاريخي"),
    GenreDto("Horror", "رعب"),
    GenreDto("Josei", "جوسي"),
    GenreDto("Lolicon", "لوليكون"),
    GenreDto("Martial Arts", "فنون القتال"),
    GenreDto("Mature", "الناضج"),
    GenreDto("Mecha", "الميكا"),
    GenreDto("Milf", "الميلف"),
    GenreDto("Psychological", "نفسي"),
    GenreDto("Romance", "رومانسي"),
    GenreDto("School Life", "حياة المدرسة"),
    GenreDto("Sci-fi", "الخيال العلمي"),
    GenreDto("Seinen", "السينين"),
    GenreDto("Shotacon", "شوتاكون"),
    GenreDto("Shoujo", "الشوجو"),
    GenreDto("Shoujo Ai", "الشوجو آي"),
    GenreDto("Shounen", "الشونين"),
    GenreDto("Shounen Ai", "الشونين آي"),
    GenreDto("Slice of Life", "شريحة من الحياة"),
    GenreDto("Smut", "فاحش"),
    GenreDto("Sports", "الرياضة"),
    GenreDto("Supernatural", "خارق للطبيعة"),
    GenreDto("Tragedy", "المأساة"),
    GenreDto("Yaoi", "ياوي"),
    GenreDto("Yuri", "يوري"),
    GenreDto("Mystery", "غموض"),
)
