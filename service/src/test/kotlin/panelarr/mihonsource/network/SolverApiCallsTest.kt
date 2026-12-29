// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Cookie
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.secret.SecretBox
import java.io.IOException
import java.nio.file.Path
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
class SolverApiCallsTest {
    @TempDir
    lateinit var dir: Path

    /** What the site answers a request with. */
    private var site: (RecordedRequest) -> MockResponse = { ok("{}") }

    /** What the solver's browser shows for a path. */
    private var page: (String) -> String = { viewerPage(REFUSAL) }
    private var solverMessage = NOT_DETECTED
    private var solverStatus = 200
    private var beforeSolution: (String) -> Unit = {}

    private val solved = Collections.synchronizedList(mutableListOf<String>())
    private val siteServer = server { site(it) }
    private val solverServer = server(::solve)
    private var time = 0L
    private val network by lazy { networks.forSource(1) }

    @AfterEach
    fun close() {
        siteServer.close()
        solverServer.close()
    }

    private data class Answer(
        val code: Int,
        val body: String,
    )

    private fun server(response: (RecordedRequest) -> MockResponse) =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) = response(request)
                }
            start()
        }

    private fun solve(request: RecordedRequest): MockResponse {
        val asked =
            Json
                .parseToJsonElement(request.body!!.utf8())
                .jsonObject
                .getValue("url")
                .jsonPrimitive.content
        val path = asked.removePrefix(siteServer.url("/").toString().trimEnd('/'))
        solved += path
        beforeSolution(path)
        val answer =
            buildJsonObject {
                put("status", "ok")
                put("message", solverMessage)
                putJsonObject("solution") {
                    put("url", asked)
                    put("status", solverStatus)
                    put("userAgent", SOLVER_AGENT)
                    putJsonArray("cookies") {
                        addJsonObject {
                            put("name", "session")
                            put("value", "solver")
                        }
                        addJsonObject {
                            put("name", "clearance")
                            put("value", "yes")
                        }
                    }
                    put("response", page(path))
                }
            }
        return MockResponse.Builder().body(answer.toString()).build()
    }

    private val networks: SourceNetworks by lazy {
        val store = FileIntegrationsStore(dir)
        store.putSolver(
            SolverSettings("s", "Solver", SolverSettings.Type.FLARESOLVERR, solverServer.url("/").toString(), asResponseFallback = true),
        )
        store.putProfile(ProfileSettings(id = "p", name = "P", solverId = "s"))
        store.assign(1, "p")
        store.assign(2, "p")
        SourceNetworks(
            ProfileResolver(store, SecretBox.load(dir.resolve("secret.key"), null)),
            dir.resolve("cookies"),
            SolverClient(OkHttpClient()),
            solverPauses = SolverPauses({ time }),
        )
    }

    private fun call(
        path: String,
        source: SourceNetwork = network,
        configure: Request.Builder.() -> Unit = {},
    ): Answer {
        val request =
            Request
                .Builder()
                .url(siteServer.url(path))
                .apply(configure)
                .build()
        return source.client
            .newCall(request)
            .execute()
            .use { Answer(it.code, it.body.string()) }
    }

    private val post: Request.Builder.() -> Unit = { post("q".toRequestBody()) }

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
        val again = assertFailsWith<ChallengeException> { call("/api/2") }
        assertContains(again.message!!, "isn't asked again")
        // Calls no copy could answer have their own pause.
        assertFailsWith<ChallengeException> { call("/api/1", configure = post) }
        val other = assertFailsWith<ChallengeException> { call("/other", configure = post) }
        assertContains(other.message!!, "isn't asked again")
        assertEquals(listOf("/api/1", "/api/1"), solved.toList())

        // Calls the site lets through are sent directly all the while.
        site = { ok("direct") }
        assertEquals(Answer(200, "direct"), call("/api/3"))

        site = { challenge() }
        time += SolverPauses.PAUSE.toNanos()
        assertFailsWith<ChallengeException> { call("/api/4") }
        assertEquals(listOf("/api/1", "/api/1", "/api/4"), solved.toList())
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
        assertEquals(listOf("/page/1", "/api/0", "/page/2"), solved.toList())
    }

    @Test
    fun `a copy with an error status doesn't exempt its pages from the pause`() {
        site = { challenge() }
        solverStatus = 404
        page = { viewerPage("[1]") }
        assertEquals(404, call("/api/1").code)

        page = { viewerPage(REFUSAL) }
        assertFailsWith<ChallengeException> { call("/api/2") }
        assertFailsWith<ChallengeException> { call("/api/3") }
        assertEquals(listOf("/api/1", "/api/2"), solved.toList())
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
        assertFailsWith<ChallengeException> { call("/api/1") }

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
            assertFailsWith<ChallengeException> { call("/$language/api/1") }
            assertFailsWith<ChallengeException> { call("/$language/api/2") }
            assertEquals(200, call("/$language/title/1").code)
        }

        assertEquals(10, solved.size)
        assertTrue(solved.none { it.endsWith("/api/2") })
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

    /** Refusals that no error object gives away: the solver's copy, or the site's answer after the round. */
    private fun unknownRefusals(): Map<String, () -> Unit> {
        fun after(
            type: String,
            body: String,
        ): () -> Unit =
            {
                val refusal =
                    MockResponse
                        .Builder()
                        .code(403)
                        .addHeader("Content-Type", type)
                        .body(body)
                        .build()
                site = { if (cleared(it)) refusal else challenge() }
            }

        fun copy(html: String): () -> Unit =
            {
                site = { challenge() }
                page = { html }
            }
        return mapOf(
            "web-page" to copy("<html><body>Home</body></html>"),
            "block-page" to copy("<html><head><title>Just a moment...</title></head></html>"),
            "text" to after("text/plain", "no"),
            "empty" to after("text/plain", ""),
            "html" to after("text/html", "<p>Members only</p>"),
            "unknown-json" to after("application/json", """{"code":403,"data":null,"trace":"x"}"""),
        )
    }

    private val jsonOnly: Request.Builder.() -> Unit = { header("Accept", "application/json") }

    private fun tryCall(path: String) = runCatching { call(path, configure = jsonOnly) }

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

    private companion object {
        const val WAIT_SECONDS = 30L
        const val SETTLE_MILLIS = 500L
        const val POLL_MILLIS = 10L
        const val CALLS = 50
        const val FEW = 3

        fun cleared(request: RecordedRequest) =
            "clearance=yes" in request.headers["Cookie"].orEmpty() && request.headers["User-Agent"] == SOLVER_AGENT

        const val NOT_DETECTED = "Challenge not detected!"
        const val DETECTED = "Challenge solved!"
        const val SOLVER_AGENT = "Solver agent"
        const val REFUSAL = """{"message":"Invalid signature"}"""

        fun ok(body: String): MockResponse = MockResponse.Builder().body(body).build()

        /** The API's own refusal, sent through a protecting proxy. */
        fun refused(): MockResponse =
            MockResponse
                .Builder()
                .code(403)
                .addHeader("Server", "cloudflare")
                .addHeader("Content-Type", "application/json")
                .body(REFUSAL)
                .build()

        fun challenge(): MockResponse =
            MockResponse
                .Builder()
                .code(403)
                .addHeader("cf-mitigated", "challenge")
                .addHeader("Content-Type", "text/html")
                .body("<html><title>Just a moment...</title></html>")
                .build()

        fun viewerPage(body: String) =
            """<html><head><meta name="color-scheme" content="light dark"><meta charset="utf-8"></head>""" +
                """<body><pre>$body</pre><div class="json-formatter-container"></div></body></html>"""
    }
}
