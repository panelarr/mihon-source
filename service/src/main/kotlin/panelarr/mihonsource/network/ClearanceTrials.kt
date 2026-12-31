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
 *
 * The user agent of one that passed is kept in the jar with its cookies, so a restart doesn't
 * take it from them.
 */
internal class ClearanceTrials(
    private val sourceId: () -> Long?,
) {
    /** What one solver answer brought, and the [CookieClears] mark of the request it came for. */
    private class Clearance(
        val agent: String,
        val cookies: List<Cookie>,
        val since: Long,
    )

    private class Trial(
        val jar: FileCookieJar,
    ) {
        var requests = 0
        var passed = false
        var latest: Clearance? = null
        val solved = mutableListOf<List<Cookie>>()
    }

    /** By host, the user agents on trial. */
    private val onTrial = ConcurrentHashMap<String, String>()

    /** By host, those of clearances without cookies: there is nothing to keep them with. */
    private val withoutCookies = ConcurrentHashMap<String, String>()

    /** By host. Requests that overlap share one, so none takes away what another is using. */
    private val trials = HashMap<String, Trial>()

    /** The user agent the clearance of [host] in [jar] is bound to, if it has one. */
    fun agentFor(
        host: String,
        jar: FileCookieJar,
    ): String? = onTrial[host] ?: jar.agents.of(owner(host)) ?: withoutCookies[host]

    /** Uses [solution] for [url]'s host. Every [begin] needs an [end]. */
    @Synchronized
    fun begin(
        solution: Solution,
        url: HttpUrl,
        jar: FileCookieJar,
    ) {
        val trial = trials.getOrPut(url.host) { Trial(jar) }
        trial.requests++
        val cookies = Challenges.toCookies(solution, url)
        solution.userAgent?.let {
            onTrial[url.host] = it
            trial.latest = Clearance(it, cookies, CookieClears.startedAt())
        }
        trial.jar.trials.hold(url, cookies)
        trial.solved += cookies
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
        trial.solved.forEach { trial.jar.trials.release(it, trial.passed) }
        if (trial.passed) trial.latest?.let { remember(host, it, trial.jar) }
        onTrial.remove(host)
    }

    /** Keeps [solution]'s clearance without a trial. */
    @Synchronized
    fun keep(
        solution: Solution,
        url: HttpUrl,
        jar: FileCookieJar,
    ) {
        val cookies = Challenges.toCookies(solution, url)
        jar.trials.keep(url, cookies)
        val agent = solution.userAgent ?: return
        val clearance = Clearance(agent, cookies, CookieClears.startedAt())
        trials[url.host]?.let {
            it.latest = clearance
            onTrial[url.host] = agent
        }
        remember(url.host, clearance, jar)
    }

    private fun remember(
        host: String,
        clearance: Clearance,
        jar: FileCookieJar,
    ) {
        // Cloudflare's clearance is one cookie among what a solver's visit leaves; elsewhere any may be it.
        val bound = clearance.cookies.filter { it.name == "cf_clearance" }.ifEmpty { clearance.cookies }
        if (bound.isEmpty()) withoutCookies[host] = clearance.agent else withoutCookies.remove(host)
        jar.agents.bind(owner(host), clearance.agent, bound, clearance.since)
    }

    private fun owner(host: String) = "${sourceId() ?: "global"}/$host"
}
