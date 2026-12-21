package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.player.PlaceholderStreamPolicy

/** A film, or an episode of a series: real streams of these are never under about 2 minutes. */
internal fun isFilmOrEpisode(contentType: String?, season: Int?, episode: Int?): Boolean {
    val type = contentType?.trim()?.lowercase() ?: return false
    if (type == "movie") return true
    return type in listOf("series", "tv", "anime") && season != null && episode != null
}

/**
 * The stream was rejected as an error card, or a film or episode plays a stream under about 2 minutes.
 */
internal fun isErrorCardPlayback(
    placeholderRejected: Boolean,
    filmOrEpisode: Boolean,
    playerDurationMs: Long
): Boolean = placeholderRejected || (filmOrEpisode && isShortPlaceholderDuration(playerDurationMs))

/**
 * An error card as above, or a film or episode stream far shorter than the title.
 */
internal fun isPlaceholderPlayback(
    placeholderRejected: Boolean,
    filmOrEpisode: Boolean,
    playerDurationMs: Long,
    longestDurationMs: Long,
    expectedRuntimeMs: Long?
): Boolean {
    if (isErrorCardPlayback(placeholderRejected, filmOrEpisode, playerDurationMs)) return true
    if (!filmOrEpisode || playerDurationMs <= 0L) return false
    if (playerDurationMs < MAX_PLACEHOLDER_LENGTH_MS &&
        playerDurationMs < longestDurationMs / PLACEHOLDER_LENGTH_DIVISOR
    ) return true
    val verdict = PlaceholderStreamPolicy.evaluate(
        contentLengthBytes = null,
        durationMs = playerDurationMs,
        expectedRuntimeMs = expectedRuntimeMs
    )
    return verdict is PlaceholderStreamPolicy.Verdict.Reject &&
        verdict.reason == PlaceholderStreamPolicy.Reason.ImplausibleDuration
}

private const val PLACEHOLDER_LENGTH_DIVISOR = 10L
private const val MAX_PLACEHOLDER_LENGTH_MS = 10L * 60_000L

/** When a placeholder film or episode stream ends, the sources list opens once, unless an error already shows. */
internal fun shouldOfferSourcesWhenPlaceholderEnds(
    placeholderPlayback: Boolean,
    alreadyHandled: Boolean,
    hasError: Boolean,
    filmOrEpisode: Boolean
): Boolean = placeholderPlayback && filmOrEpisode && !alreadyHandled && !hasError
