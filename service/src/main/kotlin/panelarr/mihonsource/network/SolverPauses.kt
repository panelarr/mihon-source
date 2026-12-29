// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import okhttp3.HttpUrl
import java.time.Duration

/**
 * Keeps requests from asking the solver again and again where it finds nothing to solve: such
 * a round gives no clearance, so the next one wouldn't either.
 *
 * A pause holds for a part of a site only. One call a copy can't answer, or whose copy is no
 * answer, mustn't keep the site's pages from the solver's copies.
 *
 * An error object says at once that the part refuses. Other refusals, such as a block page, can
 * be one page's own, so it takes a few in a row: of one URL to pause that URL, and of different
 * URLs to pause their part.
 */
class SolverPauses(
    private val nanoTime: () -> Long = System::nanoTime,
    limit: Int = LIMIT,
) {
    /** Another solver or proxy may see another site. */
    data class Site(
        val solverId: String,
        val solverUrl: String,
        val proxy: EffectiveProfile.Proxy?,
        val host: String,
    )

    /** [path] is from [pathPart]; null for all requests no copy could answer. */
    data class Part(
        val site: Site,
        val path: String?,
    )

    private data class Page(
        val part: Part,
        val url: String,
    )

    // All are guarded by `this`. A site can have any number of parts and URLs, so they are bounded.
    private val until = Bounded<Part, Long>(limit)
    private val pageUntil = Bounded<Page, Long>(limit)

    /** How often a URL was refused in a row. */
    private val pageRefusals = Bounded<Page, Int>(limit)

    /** The URLs of a part refused since a round last worked there. */
    private val refusedPages = Bounded<Part, Set<String>>(limit)

    /** Parts that let the solver's browser in without a challenge, so that its copies are the way to their pages. */
    private val copied = Bounded<Part, Unit>(limit)

    /**
     * Whether not to ask for [url] of [part] now. [copyWanted]: the solver's own copy could
     * answer the request.
     */
    @Synchronized
    fun isPaused(
        part: Part,
        url: String,
        copyWanted: Boolean,
    ): Boolean {
        if (running(pageUntil, Page(part, url))) return true
        if (copyWanted && copied[part] != null) return false
        return running(until, part)
    }

    private fun <K> running(
        pauses: MutableMap<K, Long>,
        key: K,
    ): Boolean {
        val end = pauses[key] ?: return false
        if (nanoTime() - end < 0) return true
        pauses.remove(key)
        return false
    }

    /** A round found no challenge, and the site answered with an error object or no copy could answer. */
    @Synchronized
    fun foundNothing(part: Part) {
        until[part] = nanoTime() + PAUSE.toNanos()
    }

    /** A round found no challenge and got [url] no answer, without saying why. */
    @Synchronized
    fun refused(
        part: Part,
        url: String,
    ) {
        val page = Page(part, url)
        val times = (pageRefusals[page] ?: 0) + 1
        if (times < FEW) {
            pageRefusals[page] = times
        } else {
            pageRefusals.remove(page)
            pageUntil[page] = nanoTime() + PAUSE.toNanos()
        }
        val pages = refusedPages[part].orEmpty() + url
        if (pages.size < FEW) {
            refusedPages[part] = pages
        } else {
            refusedPages.remove(part)
            foundNothing(part)
        }
    }

    /** A round got a request past the challenge of [site]: its clearance serves every part. */
    @Synchronized
    fun passed(site: Site) {
        until.keys.removeIf { it.site == site }
        pageUntil.keys.removeIf { it.part.site == site }
        pageRefusals.keys.removeIf { it.part.site == site }
        refusedPages.keys.removeIf { it.site == site }
    }

    /** The solver's copy answered [url] of [part]. */
    @Synchronized
    fun copyUsed(
        part: Part,
        url: String,
    ) {
        copied[part] = Unit
        pageUntil.remove(Page(part, url))
        pageRefusals.remove(Page(part, url))
        refusedPages.remove(part)
    }

    /** Drops the entry unused for the longest once there are more than [limit]. */
    private class Bounded<K, V>(
        private val limit: Int,
    ) : LinkedHashMap<K, V>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > limit
    }

    companion object {
        val PAUSE: Duration = Duration.ofMinutes(10)

        /** Refusals in a row that start a pause when none of them is an error object. */
        private const val FEW = 3
        private const val LIMIT = 1000
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f

        /** A language or locale, such as `en`, `pt-br` or `es-419`, as sites put them before their paths. */
        private val LANGUAGE = Regex("([a-z]{2}([-_]([a-z]{2}|[a-z]{4}|[0-9]{3}))?)|fil", RegexOption.IGNORE_CASE)

        /** The first segment of [url]'s path, and the one after it too when the first is a language. */
        fun pathPart(url: HttpUrl): String {
            val segments = url.pathSegments
            return segments.take(if (LANGUAGE.matches(segments.first())) 2 else 1).joinToString("/")
        }
    }
}
