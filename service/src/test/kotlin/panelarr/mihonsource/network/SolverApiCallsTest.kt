// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import mockwebserver3.MockResponse
import okhttp3.Cookie
import okhttp3.Request
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What becomes of calls to a site's API, and of its pages, when the site's protection steps in. */
class SolverApiCallsTest : SolverTestBase() {
    private companion object {
        const val CALLS_AT_A_TIME = 5
    }

    @Test
    fun `an API that refuses a call is no challenge, whatever server it says it is`() {
        site = { refused() }

        assertEquals(Answer(403, REFUSAL), call("/api/chapters?sig=1"))
        assertEquals(Answer(403, REFUSAL), call("/api/chapters?sig=1", configure = post))
        assertEquals(emptyList(), solved.toList())
    }

    @Test
    fun `an API call past a challenge gets the site's own answer, and later calls need no solver`() {
        solverMessage = DETECTED
        site = { if (cleared(it)) ok("${it.method} ${it.url.encodedPath}") else challenge() }

        assertEquals(Answer(200, "POST /api/1"), call("/api/1", configure = post))
        assertEquals(Answer(200, "GET /api/2"), call("/api/2"))
        assertEquals(Answer(200, "GET /page"), call("/page"))
        assertEquals(listOf("/api/1"), solved.toList())
        assertEquals(SOLVER_AGENT, network.userAgentFor(siteServer.hostName))
    }

    @Test
    fun `an API's refusal after a passed challenge is the site's own answer`() {
        solverMessage = DETECTED
        site = { if (cleared(it)) refused() else challenge() }

        assertEquals(Answer(403, REFUSAL), call("/api/1"))
        assertEquals(Answer(403, REFUSAL), call("/api/1", configure = post))
        assertEquals(listOf("/api/1"), solved.toList())
    }

    @Test
    fun `an error the solver got is no answer, and says that the site challenges`() {
        site = { challenge() }
        for (error in listOf(
            REFUSAL,
            """{"status":403,"message":"no"}""",
            """{"success":false,"data":[]}""",
            """{"error":{"code":7},"items":[]}""",
            """{"status":"error","items":[1]}""",
            """{"code":404,"message":"gone"}""",
            """{"code":"404"}""",
            """{"code":1001,"msg":"bad signature"}""",
            """{"status":false,"message":"no"}""",
            """{"detail":"Not found"}""",
            """{"code":403,"message":"no","data":{}}""",
            """{"code":"401","msg":"no","data":[]}""",
            """{"code":500,"message":"oops","data":null,"result":{}}""",
        )) {
            page = { viewerPage(error) }
            time += SolverPauses.PAUSE.toNanos()
            val failure = assertFailsWith<ChallengeException>(error) { call("/api/1") }
            assertContains(failure.message!!, "answered the solver with an error")
        }
    }

    @Test
    fun `data from the solver is the answer, also with fields errors have too`() {
        site = { challenge() }
        for (data in listOf(
            """{"status":200,"message":"ok","items":[1]}""",
            """{"error":null,"items":[]}""",
            """[1]""",
            """{"code":0}""",
            """{"code":0,"msg":"success","data":[]}""",
            """{"code":0,"msg":"success"}""",
            """{"status":true,"message":"ok","items":[]}""",
            """{"status":true,"message":"done"}""",
            """{"status":"ok","message":"done"}""",
            """{"message":"ok","result":[]}""",
            """{"message":"ok","result":{}}""",
            """{"detail":{"id":1}}""",
            """{"code":0,"detail":{"id":1,"name":"x"}}""",
            """{"id":1,"code":"404","title":"Room"}""",
            """{"code":404,"data":{}}""",
            """{"code":404,"message":"Room","data":{"id":1}}""",
            """{"code":404,"message":"Room","data":[1]}""",
            """{"code":404,"message":"Room","data":0}""",
            """{"code":200,"message":"","data":{}}""",
            """{"id":404,"message":"Room","data":{}}""",
            """{"code":1001,"message":"Room","data":{}}""",
        )) {
            page = { viewerPage(data) }
            assertEquals(Answer(200, data), call("/api/1"), data)
        }
    }

    @Test
    fun `a web page or a challenge is no answer to a call for JSON`() {
        site = { challenge() }
        page = { "<html><body>Home</body></html>" }
        assertFailsWith<ChallengeException> { call("/api/1") { header("Accept", "application/json") } }

        time += SolverPauses.PAUSE.toNanos()
        page = { "<html><head><title>Just a moment...</title></head></html>" }
        assertFailsWith<ChallengeException> { call("/page") }
    }

    @Test
    fun `a removed title at the start doesn't stop the others where only copies read JSON`() {
        site = { challenge() }
        page = { viewerPage(if (it == "/title/removed") REFUSAL else "[1]") }

        assertFailsWith<ChallengeException> { call("/title/removed") }

        assertEquals(Answer(200, "[1]"), call("/title/good"))
        assertEquals(Answer(200, "[1]"), call("/title/other"))
    }

    @Test
    fun `where no copy has worked, three titles with an error object pause the part`() {
        site = { challenge() }

        repeat(CALLS) { tryCall("/url/1") }
        assertEquals(1, solved.size, "one title is asked once")

        solved.clear()
        repeat(CALLS) { tryCall("/part/$it") }
        assertEquals(FEW, solved.size)

        // While nothing works there, one is enough for the next pause.
        repeat(2) { pause ->
            time += SolverPauses.PAUSE.toNanos()
            solved.clear()
            repeat(CALLS) { tryCall("/part/$pause-$it") }
            assertEquals(1, solved.size)
        }
    }

    @Test
    fun `a copy or a passed round lets error objects count to three again`() {
        site = { challenge() }
        for (worked in listOf("copy", "passed")) {
            repeat(CALLS) { tryCall("/$worked/$it") }
            time += SolverPauses.PAUSE.toNanos()
            if (worked == "copy") {
                // Said directly: a part with a working copy counts nothing at all.
                networks.solverPauses.copyUsed(part(worked), "/good")
                assertEquals(false, networks.solverPauses.isPaused(part(worked), "/new", copyWanted = false))
            } else {
                solverMessage = DETECTED
                site = { if (cleared(it)) ok("in") else challenge() }
                call("/elsewhere")
                solverMessage = NOT_DETECTED
                site = { challenge() }
                network.jar().clear()
                solved.clear()
                repeat(CALLS) { tryCall("/$worked/after-$it") }
                assertEquals(FEW, solved.size, worked)
            }
        }
    }

    @Test
    fun `an error object that refuses the caller pauses the part at once`() {
        site = { challenge() }
        val refusals =
            listOf(
                200 to """{"status":403,"message":"no"}""",
                200 to """{"code":429,"message":"slow down"}""",
                200 to """{"statusCode":"401","message":"no"}""",
                200 to """{"code":503,"message":"busy"}""",
                403 to REFUSAL,
                429 to REFUSAL,
            )
        refusals.forEachIndexed { index, (status, body) ->
            solverStatus = status
            page = { viewerPage(body) }
            solved.clear()

            repeat(CALLS) { tryCall("/part$index/$it") }

            assertEquals(1, solved.size, "$status $body")
        }
    }

    @Test
    fun `a refusal written inside an error object pauses the part at once, as a status would`() {
        site = { challenge() }
        val refusals =
            listOf(
                """{"error":{"code":403,"message":"no"}}""",
                """{"error":{"status":429,"message":"no"}}""",
                """{"error":{"status":"401"}}""",
                """{"errors":[{"status":"403"}]}""",
                """{"errors":[{"status_code":503,"message":"busy"}]}""",
                """{"error":403}""",
                """{"error":"Too Many Requests","status_code":429}""",
            )
        refusals.forEachIndexed { index, body ->
            page = { viewerPage(body) }
            solved.clear()

            repeat(CALLS) { tryCall("/refused$index/$it") }

            assertEquals(1, solved.size, body)
        }
    }

    @Test
    fun `a removed title's error object in error or errors still counts to three`() {
        site = { challenge() }
        val removed =
            listOf(
                """{"error":{"code":404,"message":"gone"}}""",
                """{"error":{"status":"404"}}""",
                """{"errors":[{"status":"404"}]}""",
                """{"error":404}""",
                """{"error":"Not Found","status_code":404}""",
            )
        removed.forEachIndexed { index, body ->
            page = { viewerPage(body) }
            solved.clear()

            repeat(CALLS) { tryCall("/removed$index/$it") }

            assertEquals(FEW, solved.size, body)
        }
    }

    @Test
    fun `an error object beside a challenge the solver found starts no pause`() {
        site = { challenge() }
        solverMessage = DETECTED
        page = { viewerPage("""{"error":{"code":404,"message":"gone"}}""") }

        repeat(CALLS) { tryCall("/detected/$it") }

        assertEquals(CALLS, solved.size)
    }

    @Test
    fun `a title that answers with an error object is asked again where copies work`() {
        site = { challenge() }
        page = { viewerPage(if (it == "/title/removed") REFUSAL else "[1]") }
        call("/title/good")
        solved.clear()

        repeat(CALLS_AT_A_TIME) { assertFailsWith<ChallengeException> { call("/title/removed") } }

        assertEquals(CALLS_AT_A_TIME, solved.count { it == "/title/removed" })
    }

    @Test
    fun `a copy that works still comes where the part got paused`() {
        site = { challenge() }
        page = { viewerPage("[1]") }
        call("/title/1")
        networks.solverPauses.foundNothing(part("title"))

        assertEquals(Answer(200, "[1]"), call("/title/2"))
    }

    @Test
    fun `a queued round that no copy is wanted for is skipped where the part got paused`() {
        site = { challenge() }
        page = { viewerPage("[1]") }
        call("/title/1")
        // Without the fallback a copy that worked before says nothing any more.
        store.putSolver(solverSettings(asResponseFallback = false))
        networks.configurationChanged()
        val release = CountDownLatch(1)
        beforeSolution = { if (it == "/hold") release.await(WAIT_SECONDS, TimeUnit.SECONDS) }
        solved.clear()
        val executor = Executors.newFixedThreadPool(2)
        try {
            val holding =
                executor.submit {
                    val url = siteServer.url("/hold").toString()
                    networks.solvers.solvePage(solverSettings(), url, siteServer.hostName, null, SolveWaiter({ false }, {}))
                }
            until { solved.size == 1 }
            val queued = executor.submit<Throwable?> { runCatching { call("/title/2") }.exceptionOrNull() }
            until { networks.solvers.queued() == 1 }
            networks.solverPauses.foundNothing(part("title"))
            release.countDown()
            holding.get(WAIT_SECONDS, TimeUnit.SECONDS)

            assertContains(queued.get(WAIT_SECONDS, TimeUnit.SECONDS)!!.message!!, "isn't asked again")
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
        assertEquals(listOf("/hold"), solved.toList())
    }

    @Test
    fun `after a part's pause it takes a few new URLs to pause it again`() {
        unknownRefusals().getValue("web-page")()
        repeat(FEW) { tryCall("/title/$it") }
        time += SolverPauses.PAUSE.toNanos()
        solved.clear()

        repeat(CALLS) { tryCall("/title/new-$it") }

        assertEquals(FEW, solved.size)
    }

    private fun part(path: String) = SolverPauses.Part(SolverPauses.Site("s", solverSettings().url, null, siteServer.hostName), path)

    private fun until(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!condition()) {
            check(System.nanoTime() - deadline < 0) { "condition not met; solver was asked for $solved" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    @Test
    fun `a call that accepts anything takes a web page from the solver`() {
        site = { challenge() }
        page = { "<p>fragment</p>" }

        val answer = call("/api/1") { header("Accept", "application/json, text/javascript, */*; q=0.01") }
        assertEquals(200, answer.code)
        assertContains(answer.body, "fragment")
    }

    @Test
    fun `where the solver finds no challenge it isn't asked again for a while`() {
        site = { challenge() }

        assertFailsWith<ChallengeException> { call("/api/1") }
        for (path in listOf("/api/1", "/api/2", "/api/3")) assertFailsWith<ChallengeException> { call(path) }
        val again = assertFailsWith<ChallengeException> { call("/api/4") }
        assertContains(again.message!!, "isn't asked again")
        // Calls no copy could answer have their own pause.
        assertFailsWith<ChallengeException> { call("/api/1", configure = post) }
        val other = assertFailsWith<ChallengeException> { call("/other", configure = post) }
        assertContains(other.message!!, "isn't asked again")
        val asked = listOf("/api/1", "/api/2", "/api/3", "/api/1")
        assertEquals(asked, solved.toList())

        // Calls the site lets through are sent directly all the while.
        site = { ok("direct") }
        assertEquals(Answer(200, "direct"), call("/api/3"))

        site = { challenge() }
        time += SolverPauses.PAUSE.toNanos()
        assertFailsWith<ChallengeException> { call("/api/4") }
        assertEquals(asked + "/api/4", solved.toList())
    }

    @Test
    fun `a call no copy answers doesn't keep pages from the solver's copy`() {
        val json: Request.Builder.() -> Unit = { header("Accept", "application/json") }
        val login: Request.Builder.() -> Unit = { header("Authorization", "Bearer t") }
        site = { challenge() }
        page = { if (it.startsWith("/api")) viewerPage(REFUSAL) else "<html><body>$it</body></html>" }
        val apiCalls =
            listOf<Pair<String, () -> Unit>>(
                "a POST" to { call("/api/1", configure = post) },
                "an error object as the copy" to { call("/api/1") },
                "a logged-in call" to { call("/api/1", configure = login) },
                "a web page as the copy of a call for JSON" to { call("/search", configure = json) },
                "another source's POST" to { call("/api/1", networks.forSource(2), post) },
            )

        apiCalls.forEachIndexed { index, (name, apiCall) ->
            time += SolverPauses.PAUSE.toNanos()
            assertFailsWith<ChallengeException>(name) { apiCall() }
            assertEquals(Answer(200, page("/title-$index/1")), call("/title-$index/1"), name)
        }
    }

    @Test
    fun `API calls are paused also where pages are answered by copies`() {
        site = { challenge() }
        page = { if (it.startsWith("/api")) viewerPage(REFUSAL) else "<html><body>$it</body></html>" }
        assertEquals(200, call("/page/1").code)

        repeat(5) { assertFailsWith<ChallengeException> { call("/api/$it") } }

        assertEquals(200, call("/page/2").code)
        assertEquals(listOf("/page/1", "/api/0", "/api/1", "/api/2", "/page/2"), solved.toList())
    }

    @Test
    fun `a copy with an error status doesn't exempt its pages from the pause`() {
        site = { challenge() }
        solverStatus = 404
        page = { viewerPage("[1]") }
        assertEquals(404, call("/api/1").code)

        page = { viewerPage(REFUSAL) }
        for (id in 2..5) assertFailsWith<ChallengeException> { call("/api/$id") }
        assertEquals(listOf("/api/1", "/api/2", "/api/3", "/api/4"), solved.toList())
    }

    @Test
    fun `a logged-in call gets no copy`() {
        site = { challenge() }
        page = { viewerPage("[1]") }

        val failure = assertFailsWith<ChallengeException> { call("/api/1") { header("Authorization", "Bearer t") } }

        assertContains(failure.message!!, "can't answer this request")
    }

    @Test
    fun `a refusal where the solver found no challenge pauses it and drops its cookies`() {
        site = { if (cleared(it)) refused() else challenge() }

        assertEquals(Answer(403, REFUSAL), call("/api/1"))

        assertEquals(emptyList(), network.jar().all())
        assertFailsWith<ChallengeException> { call("/api/2") }
        assertEquals(listOf("/api/1"), solved.toList())
    }

    @Test
    fun `a passed challenge ends the pauses of the site`() {
        site = { if (it.url.encodedPath == "/page" && cleared(it)) ok("in") else challenge() }
        repeat(FEW) { assertFailsWith<ChallengeException> { call("/api/before-$it") } }

        solverMessage = DETECTED
        assertEquals(Answer(200, "in"), call("/page"))
        assertFailsWith<ChallengeException> { call("/api/2") }

        assertEquals("/api/2", solved.last())
    }

    @Test
    fun `a pause that began while a solve was shared also stops the second solve`() {
        val solving = CountDownLatch(1)
        val bothChallenged = CountDownLatch(2)
        val firstOver = CountDownLatch(1)
        // One short of the pause, which the shared round then starts.
        site = { challenge() }
        repeat(FEW - 1) { tryCall("/api/before-$it") }
        solved.clear()
        site = {
            if (it.url.encodedPath == "/api/2") {
                if (cleared(it)) firstOver.await(WAIT_SECONDS, TimeUnit.SECONDS) else bothChallenged.countDown()
            } else if (!cleared(it)) {
                bothChallenged.countDown()
            }
            challenge()
        }
        beforeSolution = {
            solving.countDown()
            bothChallenged.await(WAIT_SECONDS, TimeUnit.SECONDS)
            // Time for the second request to join the solve.
            Thread.sleep(SETTLE_MILLIS)
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit { assertFailsWith<ChallengeException> { call("/api/1") } }
            assertTrue(solving.await(WAIT_SECONDS, TimeUnit.SECONDS))
            val second = executor.submit { assertFailsWith<ChallengeException> { call("/api/2") } }
            first.get(WAIT_SECONDS, TimeUnit.SECONDS)
            firstOver.countDown()
            second.get(WAIT_SECONDS, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
        assertEquals(listOf("/api/1"), solved.toList())
    }

    @Test
    fun `a solve that ends after its request gave up leaves nothing when it found no challenge`() {
        val solving = CountDownLatch(1)
        val givenUp = CountDownLatch(1)
        site = { challenge() }
        beforeSolution = {
            solving.countDown()
            givenUp.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }
        val abandoned = network.client.newCall(Request.Builder().url(siteServer.url("/api/1")).build())
        val executor = Executors.newSingleThreadExecutor()
        try {
            val first = executor.submit { assertFailsWith<IOException> { abandoned.execute() } }
            assertTrue(solving.await(WAIT_SECONDS, TimeUnit.SECONDS))
            abandoned.cancel()
            first.get(WAIT_SECONDS, TimeUnit.SECONDS)
            givenUp.countDown()
        } finally {
            executor.shutdownNow()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (networks.solvers.unfinished() > 0 && System.nanoTime() - deadline < 0) Thread.sleep(POLL_MILLIS)
        assertEquals(0, networks.solvers.unfinished())
        assertEquals(emptyList(), network.jar().all())
    }

    @Test
    fun `the pauses kept are limited, and the oldest go first`() {
        val pauses = SolverPauses({ time }, limit = 2)
        val site = SolverPauses.Site("s", "http://solver.test", null, "catalog.test")
        val parts = listOf("a", "b", "c").map { SolverPauses.Part(site, it) }

        parts.forEach(pauses::foundNothing)

        assertEquals(listOf(false, true, true), parts.map { pauses.isPaused(it, "/", copyWanted = true) })
    }

    @Test
    fun `a leading language code doesn't count as the part of the site by itself`() {
        site = { challenge() }
        page = { if ("/api/" in it) viewerPage(REFUSAL) else "<p>page</p>" }

        for (language in listOf("en", "pt-BR", "zh_Hans", "es-419", "fil")) {
            for (id in 1..FEW + 1) assertFailsWith<ChallengeException> { call("/$language/api/$id") }
            assertEquals(200, call("/$language/title/1").code)
        }

        assertEquals(20, solved.size)
        assertTrue(solved.none { it.endsWith("/api/4") })
    }

    @Test
    fun `one copy that is no error object starts no pause`() {
        site = { challenge() }
        val pages =
            mapOf(
                "/a/1" to "<html><body>Home</body></html>",
                "/b/1" to "<html><head><title>Just a moment...</title></head></html>",
                "/c/1" to "",
            )
        page = { pages[it] ?: "<p>page</p>" }

        assertFailsWith<ChallengeException> { call("/a/1") { header("Accept", "application/json") } }
        assertFailsWith<ChallengeException> { call("/b/1") }
        call("/c/1")

        for (part in listOf("a", "b", "c")) assertEquals(200, call("/$part/2").code, part)
    }

    @Test
    fun `one refusal after solving that is no error object starts no pause`() {
        val members =
            MockResponse
                .Builder()
                .code(403)
                .body("<p>Members only</p>")
                .build()
        site = { if (cleared(it)) members else challenge() }

        assertEquals(403, call("/title/1").code)
        assertEquals(403, call("/title/2").code)

        assertEquals(listOf("/title/1", "/title/2"), solved.toList())
    }

    @Test
    fun `refusals of any kind are asked about only a few times in a row`() {
        for ((kind, refuse) in unknownRefusals()) {
            refuse()
            solved.clear()

            repeat(CALLS) { tryCall("/$kind/$it") }
            assertEquals(FEW, solved.size, kind)

            // And again a few once the pause is over.
            time += SolverPauses.PAUSE.toNanos()
            repeat(CALLS) { tryCall("/$kind/$it") }
            assertEquals(2 * FEW, solved.size, kind)
        }
    }

    @Test
    fun `one page's refusals don't hold up the site's other pages`() {
        site = { challenge() }
        page = { if (it == "/title/1") "<html><head><title>Just a moment...</title></head></html>" else "<p>page</p>" }

        repeat(CALLS) { assertFailsWith<ChallengeException> { call("/title/1") } }

        assertEquals(FEW, solved.size)
        assertEquals(200, call("/title/2").code)
    }

    @Test
    fun `a copy that works starts the page's count again`() {
        site = { challenge() }
        val blocked = "<html><head><title>Just a moment...</title></head></html>"
        for (answer in listOf(blocked, blocked, "<p>page</p>", blocked, blocked, "<p>page</p>")) {
            page = { answer }
            runCatching { call("/title/1") }
        }

        assertEquals(6, solved.size)
    }

    @Test
    fun `a round that works starts the part's count again`() {
        unknownRefusals().getValue("html")()
        repeat(FEW - 1) { call("/title/$it") }

        solverMessage = DETECTED
        val refusing = site
        site = { if (cleared(it)) ok("in") else challenge() }
        call("/title/works")

        solverMessage = NOT_DETECTED
        site = refusing
        solved.clear()
        network.jar().clear()
        repeat(CALLS) { tryCall("/title/again-$it") }
        assertEquals(FEW, solved.size)
    }

    @Test
    fun `pages that need the solver's copy still get it while API calls don't ask`() {
        site = { challenge() }
        page = { "<html><body>$it</body></html>" }

        assertEquals(Answer(200, page("/page/1")), call("/page/1"))
        repeat(3) { assertFailsWith<ChallengeException> { call("/api/1", configure = post) } }
        assertEquals(Answer(200, page("/page/2")), call("/page/2"))
        assertEquals(listOf("/page/1", "/api/1", "/page/2"), solved.toList())
    }

    @Test
    fun `a round that didn't help leaves the source's cookies and user agent as they were`() {
        val url = siteServer.url("/")
        val own =
            Cookie
                .Builder()
                .name("session")
                .value("own")
                .hostOnlyDomain(url.host)
                .build()
        val agent = network.userAgentFor(url.host)
        network.jar().saveFromResponse(url, listOf(own))
        val sent = Collections.synchronizedList(mutableListOf<String?>())
        // One call is challenged; the others work, but only in the source's own session.
        site = {
            sent += it.headers["Cookie"]
            if (it.url.encodedPath == "/api/odd" || "session=own" !in it.headers["Cookie"].orEmpty()) challenge() else ok("fine")
        }

        for (message in listOf(NOT_DETECTED, DETECTED)) {
            solverMessage = message
            time += SolverPauses.PAUSE.toNanos()
            assertFailsWith<ChallengeException> { call("/api/odd") }
            assertTrue("session=solver" in sent.last()!! && "clearance=yes" in sent.last()!!, "no solver cookies")
            assertEquals(listOf(own), network.jar().all())
            assertEquals(agent, network.userAgentFor(url.host))
            assertEquals(Answer(200, "fine"), call("/api/other"))
        }
    }

    @Test
    fun `an unreadable answer's kind is known to the call, also for requests on other threads`() {
        fun kindOf(path: String): LastAnswer.Kind? {
            val last = LastAnswer()
            runBlocking {
                withContext(Dispatchers.IO + last.element()) {
                    network.client
                        .newCall(Request.Builder().url(siteServer.url(path)).build())
                        .await()
                        .close()
                }
            }
            return last.kind
        }
        site = { refused() }
        assertEquals("HTTP 403, application/json, not through the solver", kindOf("/api/1?sig=secret").toString())

        site = { challenge() }
        page = { viewerPage("[1]") }
        assertEquals("HTTP 200, application/json, the solver's copy", kindOf("/api/1").toString())

        solverMessage = DETECTED
        site = { if (cleared(it)) ok("{}") else challenge() }
        assertEquals("HTTP 200, no content type, from the site after a solver round", kindOf("/api/1").toString())
    }
}
