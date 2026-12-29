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
        var rounds = 0

        /** The solvers' cookies, with the [CookieClears] mark of the request each came for. */
        val solved = mutableMapOf<Cookie, Long>()
        val passed = mutableListOf<Cookie>()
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
            // Not a solver's: what is there now, or that nothing is, is newer than any clearance that passed.
            if (current !in entry.solved) entry.passed.clear()
            if (current != null && current !in entry.solved) {
                // Read under the jar's lock, so only a clear or import from now on makes it out of date.
                entry.own = current
                entry.since = jar.generation
            }
            entry.rounds++
            entry.solved[cookie] = CookieClears.startedAt()
        }
        jar.saveFromResponse(url, cookies)
    }

    /** Stores a clearance that is kept without a trial: rounds still running don't take it away. */
    fun keep(
        url: HttpUrl,
        cookies: List<Cookie>,
    ) = synchronized(jar) {
        cookies.forEach { cookie ->
            held[key(cookie)]?.let {
                it.solved[cookie] = CookieClears.startedAt()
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
            if (passed) entry.passed += cookie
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
            if (current != null && current !in entry.passed) jar.merge(listOf(entry.passed.last()))
            return
        }
        if (current != null) jar.removeIf { it == current }
        entry.own?.let { jar.merge(listOf(it), since = entry.since) }
    }

    private fun key(cookie: Cookie) = Key(cookie.name, cookie.domain, cookie.path)
}
