// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import okhttp3.Cookie
import okhttp3.HttpUrl

/**
 * The cookies solvers put into one jar whose rounds aren't over yet. It is kept per jar, because
 * rounds of two hosts of a domain, or of sources sharing the jar, can replace the same cookie:
 * each on its own would take the other's for the source's, and put it back.
 */
internal class CookieTrials(
    private val jar: FileCookieJar,
) {
    private data class Key(
        val name: String,
        val domain: String,
        val path: String,
    )

    private class Held(
        /** What the source had there, and the [CookieClears] mark of the request that saw it. */
        var own: Cookie?,
        var since: Long,
    ) {
        /** The user agents bound to [own], which go from the jar with it when the site removes it. */
        var agents: Map<String, String> = emptyMap()
        var rounds = 0

        /** The solvers' cookies, with the [CookieClears] mark of the latest request each came for. */
        val solved = mutableMapOf<Cookie, Long>()
        val passed = mutableListOf<Cookie>()

        /** The solvers' cookies from before what is there was last changed by something else. */
        val older = mutableSetOf<Cookie>()
    }

    // Guarded by the jar, so that nothing is stored between a look at it and the change.
    private val held = HashMap<Key, Held>()

    /** Stores a round's cookies. Every call needs a [release] of the same ones. */
    fun hold(
        url: HttpUrl,
        cookies: List<Cookie>,
    ) = synchronized(jar) {
        val present = jar.all().associateBy(::key)
        cookies.associateBy(::key).forEach { (key, cookie) ->
            val current = present[key]
            val entry = held.getOrPut(key) { Held(current, jar.generation) }
            saw(entry, current)
            entry.rounds++
            entry.came(cookie)
        }
        jar.saveFromResponse(url, cookies)
    }

    /** Stores a clearance that is kept without a trial: rounds still running don't take it away. */
    fun keep(
        url: HttpUrl,
        cookies: List<Cookie>,
    ) = synchronized(jar) {
        val present = jar.all().associateBy(::key)
        cookies.associateBy(::key).forEach { (key, cookie) ->
            held[key]?.let {
                saw(it, present[key])
                it.came(cookie)
                it.passed += cookie
            }
        }
        jar.saveFromResponse(url, cookies)
    }

    /**
     * A round that stored [cookies] is over; [passed] when it got past the challenge. Once no
     * round holds a cookie any more, one that passed stays, else what the source had comes back.
     */
    fun release(
        cookies: List<Cookie>,
        passed: Boolean,
    ) = synchronized(jar) {
        cookies.associateBy(::key).forEach { (key, cookie) ->
            val entry = held.getValue(key)
            if (passed && cookie !in entry.older) entry.passed += cookie
            if (--entry.rounds == 0) {
                held.remove(key)
                settle(key, entry)
            }
        }
    }

    private fun settle(
        key: Key,
        entry: Held,
    ) {
        val current = jar.all().find { key(it) == key }
        // What the site set meanwhile is newer than anything here.
        if (current != null && current !in entry.solved) return
        entry.passed.removeAll { jar.outdated(it, entry.solved.getValue(it)) }
        if (entry.passed.isNotEmpty()) {
            val last = entry.passed.last()
            // With its own round's mark: the request ending now may be from before a clear.
            if (current != null && current !in entry.passed) jar.merge(listOf(last), since = entry.solved.getValue(last))
            return
        }
        // Put back over the solver's rather than after removing it, which would lose the user agent bound to it.
        val own = entry.own?.takeUnless { jar.outdated(it, entry.since) }
        if (own != null) {
            jar.merge(listOf(own), since = entry.since)
            if (jar.agents.written(own).isEmpty()) {
                jar.agents.read(own, entry.agents)
                jar.persist()
            }
        } else if (current != null) {
            jar.removeIf { it == current }
        }
    }

    /**
     * Looks at [current], what the jar has now before a solver's cookie goes over it. If it isn't
     * a solver's, it, or that nothing is there, is newer than any clearance that passed.
     */
    private fun saw(
        entry: Held,
        current: Cookie?,
    ) {
        if (current in entry.solved) return
        entry.passed.clear()
        entry.older += entry.solved.keys
        if (current == null) return
        // Read under the jar's lock, so only a clear or import from now on makes it out of date.
        entry.own = current
        entry.agents = jar.agents.written(current).toMap()
        entry.since = jar.generation
    }

    private fun Held.came(cookie: Cookie) {
        solved.merge(cookie, CookieClears.startedAt(), ::maxOf)
        older -= cookie
    }

    private fun key(cookie: Cookie) = Key(cookie.name, cookie.domain, cookie.path)
}
