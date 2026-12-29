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
import java.nio.file.Path
import java.util.Collections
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

    private val solved = Collections.synchronizedList(mutableListOf<String>())
    private val siteServer = server { site(it) }
    private val solverServer = server(::solve)
    private var time = 0L
    private val network by lazy { network() }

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
        val answer =
            buildJsonObject {
                put("status", "ok")
                put("message", solverMessage)
                putJsonObject("solution") {
                    put("url", asked)
                    put("status", 200)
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

    private fun network(): SourceNetwork {
        val store = FileIntegrationsStore(dir)
        store.putSolver(
            SolverSettings("s", "Solver", SolverSettings.Type.FLARESOLVERR, solverServer.url("/").toString(), asResponseFallback = true),
        )
        store.putProfile(ProfileSettings(id = "p", name = "P", solverId = "s"))
        store.assign(1, "p")
        return SourceNetworks(
            ProfileResolver(store, SecretBox.load(dir.resolve("secret.key"), null)),
            dir.resolve("cookies"),
            SolverClient(OkHttpClient()),
            solverPauses = SolverPauses { time },
        ).forSource(1)
    }

    private fun call(
        path: String,
        configure: Request.Builder.() -> Unit = {},
    ): Answer {
        val request =
            Request
                .Builder()
                .url(siteServer.url(path))
                .apply(configure)
                .build()
        return network.client
            .newCall(request)
            .execute()
            .use { Answer(it.code, it.body.string()) }
    }

    private val post: Request.Builder.() -> Unit = { post("q".toRequestBody()) }

    @Test
    fun `an API that refuses a call is no challenge, whatever server it says it is`() {
        site = { refused() }

        assertEquals(Answer(403, REFUSAL), call("/api/chapters?sig=1"))
        assertEquals(Answer(403, REFUSAL), call("/api/chapters?sig=1", post))
        assertEquals(emptyList(), solved.toList())
    }

    @Test
    fun `an API call past a challenge gets the site's own answer, and later calls need no solver`() {
        solverMessage = DETECTED
        site = { if (cleared(it)) ok("${it.method} ${it.url.encodedPath}") else challenge() }

        assertEquals(Answer(200, "POST /api/1"), call("/api/1", post))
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
        assertEquals(Answer(403, REFUSAL), call("/api/1", post))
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
        )) {
            page = { viewerPage(data) }
            assertEquals(Answer(200, data), call("/api/1"))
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
    fun `where the solver finds no challenge it isn't asked again for a while`() {
        site = { challenge() }

        assertFailsWith<ChallengeException> { call("/api/1") }
        for (configure in listOf<Request.Builder.() -> Unit>({}, post)) {
            val failure = assertFailsWith<ChallengeException> { call("/api/2", configure) }
            assertContains(failure.message!!, "isn't asked again")
        }
        assertEquals(listOf("/api/1"), solved.toList())

        // Calls the site lets through are sent directly all the while.
        site = { ok("direct") }
        assertEquals(Answer(200, "direct"), call("/api/3"))

        site = { challenge() }
        time += SolverPauses.PAUSE.toNanos()
        assertFailsWith<ChallengeException> { call("/api/4", post) }
        assertEquals(listOf("/api/1", "/api/4"), solved.toList())
    }

    @Test
    fun `pages that need the solver's copy still get it while API calls don't ask`() {
        site = { challenge() }
        page = { "<html><body>$it</body></html>" }

        assertEquals(Answer(200, page("/page/1")), call("/page/1"))
        repeat(3) { assertFailsWith<ChallengeException> { call("/api/1", post) } }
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
