package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.toFeedPage
import kotlinx.serialization.json.JsonObject

/**
 * B9: large-playlist pagination jumps (limusic #536).
 *
 * A playlist continuation token encodes the position of the page it points at, so pages beyond
 * the next one can be requested directly (`YtmContinuation.at`) instead of walking one token at
 * a time — a 2,000-track playlist takes a handful of round trips instead of ~19 per 1,000 tracks.
 *
 * Only tokens of the exact known shape are rewritten (anything else — a sorted list, a new field
 * YouTube adds — yields null and we walk as before). Built pages are merged only when they do not
 * repeat rows we already have; the first bad page ends the run, so the worst case is the old
 * one-page-per-call behaviour.
 */
internal object YtmPagination {
    /** Rows per playlist page (YouTube hands out 100-row playlist shelves). */
    const val PAGE_ROWS: Long = 100

    /** How many pages beyond the next one to fetch ahead in one call. */
    const val PAGES_AHEAD: Int = 3

    /**
     * [firstPage] plus up to [PAGES_AHEAD] pages fetched positionally from its [nextCursor][
     * dev.brahmkshatriya.echo.models.FeedPage.nextCursor]. Falls back to [firstPage] unchanged
     * whenever the token shape or the answers do not allow a safe jump.
     */
    suspend fun fetchPlaylistPageAhead(
        browseContinuation: suspend (String) -> JsonObject,
        firstPage: FeedPage<Track>,
    ): FeedPage<Track> {
        val base = firstPage.nextCursor ?: return firstPage
        val start = YtmContinuation.position(base) ?: return firstPage
        // A short first page means a short list; nothing to gain from jumping.
        if (firstPage.items.size < PAGE_ROWS.toInt() / 2) return firstPage

        val items = firstPage.items.toMutableList()
        val seen = items.mapTo(mutableSetOf()) { it.id }
        var cursor = base
        var merged = 0
        for (k in 1..PAGES_AHEAD) {
            val token = YtmContinuation.at(base, start + k * PAGE_ROWS) ?: break
            val root = runCatching { browseContinuation(token) }.getOrNull() ?: break
            val page = YtmParsers.parseListTracks(root)
            if (page.items.isEmpty()) break
            // Without the response's own position we cannot tell drift-overlap from a page that
            // answers some other position, so any repeated row ends the run (limusic join_page is
            // stricter still; worst case here is the old one-page-per-call behaviour).
            if (page.items.any { it.id in seen }) break
            page.items.forEach { if (seen.add(it.id)) items.add(it) }
            cursor = page.nextCursor ?: cursor
            merged++
        }
        if (merged == 0) return firstPage
        return items.toFeedPage(nextCursor = cursor)
    }
}