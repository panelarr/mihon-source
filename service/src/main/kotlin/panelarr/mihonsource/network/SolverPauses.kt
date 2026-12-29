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

    // Both are guarded by `this`. A site can have any number of parts, so they are bounded.
    private val until = Bounded<Part, Long>(limit)

    /** Parts that let the solver's browser in without a challenge, so that its copies are the way to their pages. */
    private val copied = Bounded<Part, Unit>(limit)

    /** Whether not to ask for [part] now. [copyWanted]: the solver's own copy could answer the request. */
    @Synchronized
    fun isPaused(
        part: Part,
        copyWanted: Boolean,
    ): Boolean {
        if (copyWanted && copied[part] != null) return false
        val end = until[part] ?: return false
        if (nanoTime() - end < 0) return true
        until.remove(part)
        return false
    }

    /** A round found no challenge and got the request no answer. */
    @Synchronized
    fun foundNothing(part: Part) {
        until[part] = nanoTime() + PAUSE.toNanos()
    }

    /** A round got a request past the challenge of [site]: its clearance serves every part. */
    @Synchronized
    fun passed(site: Site) {
        until.keys.removeIf { it.site == site }
    }

    /** The solver's copy answered a request to [part]. */
    @Synchronized
    fun copyUsed(part: Part) {
        copied[part] = Unit
    }

    /** Drops the entry unused for the longest once there are more than [limit]. */
    private class Bounded<K, V>(
        private val limit: Int,
    ) : LinkedHashMap<K, V>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > limit
    }

    companion object {
        val PAUSE: Duration = Duration.ofMinutes(10)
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
