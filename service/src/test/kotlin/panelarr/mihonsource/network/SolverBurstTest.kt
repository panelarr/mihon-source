// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import mockwebserver3.MockResponse
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** How many solver rounds calls cost where the solver gets them nothing. */
class SolverBurstTest : SolverTestBase() {
    /** Runs [calls] at once; the first round is only answered once all of them wait for it. */
    private fun atOnce(calls: List<() -> Unit>): List<Throwable?> {
        beforeSolution = {
            if (solved.size == 1) {
                until { networks.solvers.waiting() == calls.size }
            } else {
                // Long enough for the request of the round before to have said what it got.
                Thread.sleep(ROUND_MILLIS)
            }
        }
        val executor = Executors.newFixedThreadPool(calls.size)
        try {
            return calls
                .map { call -> executor.submit<Throwable?> { runCatching(call).exceptionOrNull() } }
                .map { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
            beforeSolution = {}
        }
    }

    private fun until(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!condition() && System.nanoTime() - deadline < 0) Thread.sleep(POLL_MILLIS)
    }

    @Test
    fun `a burst at a refusing site costs a few rounds, not one for each call`() {
        site = { challenge() }
        page = { "<html><body>Home</body></html>" }

        val failures = atOnce(List(BURST) { { call("/title/$it", configure = jsonOnly) } })

        assertTrue(failures.all { it is ChallengeException }, failures.toString())
        // The one already under way when the third is judged may still run.
        assertTrue(solved.size in FEW..FEW + 2, "${solved.size} rounds")
        assertTrue(failures.count { "isn't asked again" in it!!.message!! } >= BURST - FEW - 2)
    }

    @Test
    fun `a burst of calls no copy could answer stops too`() {
        site = { challenge() }

        val failures = atOnce(List(BURST) { { call("/api/$it", configure = post) } })

        assertTrue(failures.all { it is ChallengeException }, failures.toString())
        assertEquals(1, solved.size)
    }

    @Test
    fun `a burst at an API that refuses everything costs three rounds`() {
        val ended = AtomicInteger()
        // The first request's retry is held until all the others have ended: what the next rounds
        // find must not depend on how fast it says what it got.
        site = {
            if (cleared(it) && solved.firstOrNull() == it.url.encodedPath) until { ended.get() == BURST - 1 }
            challenge()
        }
        val calls =
            List(BURST) {
                {
                    try {
                        call("/api/$it")
                    } finally {
                        ended.incrementAndGet()
                    }
                    Unit
                }
            }

        val failures = atOnce(calls)

        assertTrue(failures.all { it is ChallengeException }, failures.toString())
        assertEquals(FEW, solved.size)
    }

    @Test
    fun `a queued round still runs for the part of the site that isn't paused`() {
        site = { challenge() }
        page = { if (it.startsWith("/api")) viewerPage(REFUSAL) else "<p>page</p>" }
        val calls =
            List(CALLS_AT_ONCE) {
                {
                    call("/api/$it")
                    Unit
                }
            } + { assertEquals(200, call("/title/1").code) }

        val failures = atOnce(calls)

        assertEquals(null, failures.last())
        assertTrue("/title/1" in solved, solved.toString())
    }

    @Test
    fun `calls that share a round count as one refusal`() {
        site = { challenge() }
        page = { "<html><body>Home</body></html>" }

        atOnce(List(FEW) { { call("/title/1", configure = jsonOnly) } })
        assertEquals(1, solved.size)

        repeat(CALLS) { tryCall("/title/1") }
        assertEquals(FEW, solved.size)
    }

    @Test
    fun `refusals by the site after one shared round count as one`() {
        site = {
            if (cleared(it)) {
                MockResponse
                    .Builder()
                    .code(403)
                    .body("no")
                    .build()
            } else {
                challenge()
            }
        }

        atOnce(List(FEW) { { assertEquals(403, call("/title/$it").code) } })
        assertEquals(1, solved.size)

        repeat(CALLS) { runCatching { call("/title/next-$it") } }
        assertEquals(FEW, solved.size)
    }

    @Test
    fun `a round that found a challenge doesn't count as a refusal`() {
        site = { challenge() }
        page = { "<html><body>Home</body></html>" }
        solverMessage = DETECTED

        repeat(CALLS_AT_ONCE) { tryCall("/title/1") }

        assertEquals(CALLS_AT_ONCE, solved.size)
    }

    @Test
    fun `after a pause it takes a few new refusals again, for a URL and for a part`() {
        unknownRefusals().getValue("web-page")()
        for (paths in listOf(List(CALLS) { "/url/1" }, List(CALLS) { "/part/$it" })) {
            solved.clear()
            paths.forEach(::tryCall)
            time += SolverPauses.PAUSE.toNanos()
            solved.clear()
            paths.take(FEW).forEach(::tryCall)
            assertEquals(FEW, solved.size, paths.first())
            tryCall(paths[FEW])
            assertEquals(FEW, solved.size, paths.first())
            time += SolverPauses.PAUSE.toNanos()
        }
    }

    @Test
    fun `a round that passes ends a URL's pause and its count`() {
        unknownRefusals().getValue("web-page")()
        val refusing = site
        repeat(CALLS) { tryCall("/paused/1") }
        repeat(FEW - 1) { tryCall("/counted/1") }

        solverMessage = DETECTED
        site = { if (cleared(it)) ok("in") else challenge() }
        call("/other/works")

        solverMessage = NOT_DETECTED
        site = refusing
        network.jar().clear()
        for (path in listOf("/paused/1", "/counted/1")) {
            solved.clear()
            repeat(CALLS) { tryCall(path) }
            assertEquals(FEW, solved.size, path)
        }
    }

    // Once a part's copies work its pause no longer holds up copies, so no call shows the count.
    @Test
    fun `a copy that works starts the part's count again`() {
        val pauses = SolverPauses({ time })
        val part = SolverPauses.Part(SolverPauses.Site("s", "http://solver.test", null, "catalog.test"), "title")

        repeat(FEW - 1) { pauses.refused(part, "/title/$it") }
        pauses.copyUsed(part, "/title/good")
        repeat(FEW - 1) { pauses.refused(part, "/title/again-$it") }

        assertEquals(false, pauses.isPaused(part, "/title/new", copyWanted = false))
    }

    @Test
    fun `a paused URL stays paused in a part whose copies work`() {
        site = { challenge() }
        page = { if (it == "/title/bad") "<html><head><title>Just a moment...</title></head></html>" else "<p>page</p>" }

        repeat(CALLS) { runCatching { call("/title/bad") } }
        assertEquals(200, call("/title/good").code)
        solved.clear()
        val failure = assertFailsWith<ChallengeException> { call("/title/bad") }

        assertContains(failure.message!!, "isn't asked again")
        assertEquals(emptyList(), solved.toList())
    }

    private companion object {
        const val BURST = 60
        const val CALLS_AT_ONCE = 6
        const val ROUND_MILLIS = 100L
    }
}
