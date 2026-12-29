// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps requests from asking the solver again and again for a site where it finds nothing to
 * solve: such a round gives no clearance, so the next one wouldn't either.
 */
class SolverPauses(
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** Another solver or proxy may see another site. */
    data class Site(
        val solverId: String,
        val solverUrl: String,
        val proxy: EffectiveProfile.Proxy?,
        val host: String,
    )

    private val until = ConcurrentHashMap<Site, Long>()

    /** Sites that let the solver's browser in without a challenge, so that its copies are the way to their pages. */
    private val copied = ConcurrentHashMap.newKeySet<Site>()

    /** Whether not to ask for [site] now. [copyWanted]: the solver's own copy could answer the request. */
    fun isPaused(
        site: Site,
        copyWanted: Boolean,
    ): Boolean {
        if (copyWanted && site in copied) return false
        val end = until[site] ?: return false
        if (nanoTime() - end < 0) return true
        until.remove(site, end)
        return false
    }

    /** A round found no challenge and got the request no answer. */
    fun foundNothing(site: Site) {
        until[site] = nanoTime() + PAUSE.toNanos()
    }

    /** A round got a request past the challenge of [site]. */
    fun passed(site: Site) {
        until.remove(site)
    }

    /** The solver's copy answered a request to [site]. */
    fun copyUsed(site: Site) {
        copied += site
    }

    companion object {
        val PAUSE: Duration = Duration.ofMinutes(10)
    }
}
