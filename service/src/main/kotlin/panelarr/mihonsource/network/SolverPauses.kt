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
 * Most refusals, such as a block page, can be one page's own, so it takes a few in a row: of one
 * URL to pause that URL, and of different URLs to pause their part. Some say at once that the
 * part refuses, such as an answer that refuses the caller.
 *
 * An error object as the solver's copy can be one page's own too, such as for a title the site
 * removed. It pauses its URL, and a few URLs their part, while no copy has worked there. A part
 * that has been paused needs only one more to be paused again, until something works there.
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

    /** The URL of a part whose first copy was an error object, until it is known whether a copy was needed. */
    private val unsure = Bounded<Part, String>(limit)

    /** Parts paused since something last worked there. */
    private val refusing = Bounded<Part, Unit>(limit)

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

    /**
     * A round found no challenge, and the site's answer says that the whole part is refused, or no
     * copy could answer.
     */
    @Synchronized
    fun foundNothing(part: Part) {
        until[part] = nanoTime() + PAUSE.toNanos()
        refusing[part] = Unit
    }

    /**
     * The solver's page of [url] was an error object, but the request hasn't tried the clearance
     * yet. It counts for the part together with further error objects.
     */
    @Synchronized
    fun mayBeErrorObject(
        part: Part,
        url: String,
    ) {
        unsure[part] = url
    }

    /** The site answered [url] itself. */
    @Synchronized
    fun copyNotNeeded(
        part: Part,
        url: String,
    ) {
        unsure.remove(part, url)
    }

    /** A round found no challenge, and the solver's copy of [url] was an error object. */
    @Synchronized
    fun errorObject(
        part: Part,
        url: String,
    ) {
        // Where copies have worked, the part's pause doesn't hold them up, and the URL gets none.
        if (copied[part] != null || refusing[part] != null) {
            foundNothing(part)
        } else {
            pageUntil[Page(part, url)] = nanoTime() + PAUSE.toNanos()
            countForPart(part, url, unsure[part])
        }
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
        countForPart(part, url)
    }

    private fun countForPart(
        part: Part,
        url: String,
        alsoCounted: String? = null,
    ) {
        val pages = refusedPages[part].orEmpty() + url
        if ((pages + listOfNotNull(alsoCounted)).size < FEW) {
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
        refusing.keys.removeIf { it.site == site }
        unsure.keys.removeIf { it.site == site }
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
        refusing.remove(part)
        unsure.remove(part)
    }

    /** Drops the entry unused for the longest once there are more than [limit]. */
    private class Bounded<K, V>(
        private val limit: Int,
    ) : LinkedHashMap<K, V>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > limit
    }

    companion object {
        val PAUSE: Duration = Duration.ofMinutes(10)

        /** Refusals in a row that start a pause. */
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
