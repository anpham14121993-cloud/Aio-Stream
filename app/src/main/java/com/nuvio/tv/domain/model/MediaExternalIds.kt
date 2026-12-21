package com.nuvio.tv.domain.model

data class MediaExternalIds(
    val imdb: String? = null,
    val tmdb: Long? = null,
    val tvdb: String? = null,
    val trakt: Long? = null,
    val simkl: Long? = null,
    val mal: Long? = null,
    val anidb: Long? = null,
    val anilist: Long? = null,
    val kitsu: Long? = null,
    val mdblist: String? = null
) {
    val hasAny: Boolean
        get() = listOf(imdb, tmdb, tvdb, trakt, simkl, mal, anidb, anilist, kitsu, mdblist).any { it != null }

    fun mergeMissing(other: MediaExternalIds): MediaExternalIds = MediaExternalIds(
        imdb = imdb ?: other.imdb,
        tmdb = tmdb ?: other.tmdb,
        tvdb = tvdb ?: other.tvdb,
        trakt = trakt ?: other.trakt,
        simkl = simkl ?: other.simkl,
        mal = mal ?: other.mal,
        anidb = anidb ?: other.anidb,
        anilist = anilist ?: other.anilist,
        kitsu = kitsu ?: other.kitsu,
        mdblist = mdblist ?: other.mdblist
    )
}

fun parseMediaExternalIds(rawValue: String?): MediaExternalIds {
    if (rawValue.isNullOrBlank()) return MediaExternalIds()
    val full = rawValue.trim()
    if (full.startsWith("tt", ignoreCase = true)) {
        return MediaExternalIds(imdb = full.substringBefore(':'))
    }
    val prefix = full.substringBefore(':').lowercase()
    val value = full.substringAfter(':', "").substringBefore(':').trim()
    return when (prefix) {
        "imdb" -> MediaExternalIds(imdb = value.takeIf(String::isNotBlank))
        "tmdb" -> MediaExternalIds(tmdb = value.toLongOrNull())
        "tvdb" -> MediaExternalIds(tvdb = value.takeIf(String::isNotBlank))
        "trakt" -> MediaExternalIds(trakt = value.toLongOrNull())
        "simkl" -> MediaExternalIds(simkl = value.toLongOrNull())
        "mal" -> MediaExternalIds(mal = value.toLongOrNull())
        "anidb" -> MediaExternalIds(anidb = value.toLongOrNull())
        "anilist" -> MediaExternalIds(anilist = value.toLongOrNull())
        "kitsu" -> MediaExternalIds(kitsu = value.toLongOrNull())
        "mdblist" -> MediaExternalIds(mdblist = value.takeIf(String::isNotBlank))
        else -> MediaExternalIds(trakt = full.toLongOrNull())
    }
}

data class ParsedContentIds(
    val trakt: Int? = null,
    val imdb: String? = null,
    val tmdb: Int? = null,
    val simkl: Long? = null
)

fun parseContentIds(contentId: String?): ParsedContentIds {
    if (contentId.isNullOrBlank()) return ParsedContentIds()
    val raw = contentId.trim()
    if (raw.startsWith("tt")) {
        return ParsedContentIds(imdb = raw.substringBefore(':'))
    }
    if (raw.startsWith("tmdb:", ignoreCase = true)) {
        return ParsedContentIds(tmdb = raw.substringAfter(':').toIntOrNull())
    }
    if (raw.startsWith("trakt:", ignoreCase = true)) {
        return ParsedContentIds(trakt = raw.substringAfter(':').toIntOrNull())
    }
    if (raw.startsWith("simkl:", ignoreCase = true)) {
        return ParsedContentIds(simkl = raw.substringAfter(':').toLongOrNull())
    }
    val numeric = raw.substringBefore(':').toIntOrNull()
    return if (numeric != null) ParsedContentIds(trakt = numeric) else ParsedContentIds()
}

private val RELEASE_YEAR_PATTERN = Regex("(19|20)\\d{2}")

fun extractReleaseYear(value: String?): Int? = value
    ?.let { RELEASE_YEAR_PATTERN.find(it)?.value }
    ?.toIntOrNull()
