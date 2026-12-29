// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import okhttp3.Cookie
import okhttp3.HttpUrl
import java.util.concurrent.ConcurrentHashMap

/**
 * The clearances solvers got for one source's hosts: cookies, which go into the source's jar,
 * and the user agent they are bound to.
 *
 * A clearance is on trial until a request gets past the site's challenge with it. When none
 * does, the cookies and user agent the source had before come back: the solver's are those of a
 * stranger's visit, and keeping them could break the calls that worked without a solver.
 */
internal class ClearanceTrials {
    private class Trial(
        val jar: FileCookieJar,
        val agentBefore: String?,
    ) {
        var requests = 0
        var passed = false
        val solved = mutableSetOf<Cookie>()
        val replaced = mutableMapOf<Triple<String, String, String>, Cookie>()
    }

    private val agents = ConcurrentHashMap<String, String>()

    /** By host. Requests that overlap share one, so none takes away what another is using. */
    private val trials = HashMap<String, Trial>()

    /** The user agent the clearance of [host] is bound to, if it has one. */
    fun agentFor(host: String): String? = agents[host]

    /** Uses [solution] for [url]'s host. Every [begin] needs an [end]. */
    @Synchronized
    fun begin(
        solution: Solution,
        url: HttpUrl,
        jar: FileCookieJar,
    ) {
        val trial = trials.getOrPut(url.host) { Trial(jar, agents[url.host]) }
        trial.requests++
        val cookies = Challenges.toCookies(solution, url)
        val keys = cookies.map(::key).toSet()
        trial.jar
            .all()
            .filter { key(it) in keys && it !in trial.solved }
            .forEach { trial.replaced[key(it)] = it }
        trial.solved += cookies
        keep(solution, url, trial.jar)
    }

    /** A request that used the clearance of [host] is over; [passed] when it got past the challenge. */
    @Synchronized
    fun end(
        host: String,
        passed: Boolean,
    ) {
        val trial = trials.getValue(host)
        trial.passed = trial.passed || passed
        if (--trial.requests > 0) return
        trials.remove(host)
        if (trial.passed) return
        if (trial.agentBefore == null) agents.remove(host) else agents[host] = trial.agentBefore
        trial.jar.removeIf { it in trial.solved }
        // What the site set meanwhile is newer than what the solver's cookies replaced.
        val present =
            trial.jar
                .all()
                .map(::key)
                .toSet()
        trial.jar.merge(
            trial.replaced
                .filterKeys { it !in present }
                .values
                .toList(),
        )
    }

    /** Keeps [solution]'s clearance without a trial. */
    fun keep(
        solution: Solution,
        url: HttpUrl,
        jar: FileCookieJar,
    ) {
        solution.userAgent?.let { agents[url.host] = it }
        jar.saveFromResponse(url, Challenges.toCookies(solution, url))
    }

    private fun key(cookie: Cookie) = Triple(cookie.name, cookie.domain, cookie.path)
}
