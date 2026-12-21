package com.nuvio.tv.domain.model

/**
 * Titles in the local Library and currently in progress, under every id each one is known by.
 * Home's two "Also hide" switches and Scout's picks both read this.
 */
data class ListedTitles(
    val planIds: Set<String> = emptySet(),
    val watchingIds: Set<String> = emptySet(),
    val planListKeys: Set<String> = emptySet(),
    val watchingListKeys: Set<String> = emptySet()
) {
    fun isPlanned(id: String): Boolean = id in planIds
    fun isWatching(id: String): Boolean = id in watchingIds
}

/** Watching counts what is part way through in Continue watching; Plan counts local Library items. */
fun listedTitles(
    items: List<LibraryEntry>,
    inProgressIds: List<String> = emptyList()
): ListedTitles {
    val planIds = hashSetOf<String>()
    items.forEach { entry ->
        planIds += entry.titleIds()
    }
    return ListedTitles(
        planIds = planIds,
        watchingIds = HashSet(inProgressIds)
    )
}

private fun LibraryEntry.titleIds(): List<String> = listOfNotNull(
    id,
    imdbId,
    tmdbId?.let { "tmdb:$it" }
)
