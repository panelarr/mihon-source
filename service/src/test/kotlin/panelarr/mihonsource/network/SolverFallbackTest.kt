// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.secret.SecretBox
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/** The answer built from the solver's page, when the site still challenges after solving. */
class SolverFallbackTest {
    @TempDir
    lateinit var dir: Path

    private val json = """{"a":1}"""

    private fun viewerPage(body: String) =
        """<html><head><meta name="color-scheme" content="light dark"><meta charset="utf-8"></head>""" +
            """<body><pre>$body</pre><div class="json-formatter-container"></div></body></html>"""

    private fun htmlPage(body: String) = "<html><head></head><body><pre>$body</pre></body></html>"

    private data class Answer(
        val code: Int,
        val type: String?,
        val body: String,
    )

    private class Run(
        val answers: List<Answer>,
        val solved: List<String>,
        val solvingAtOnce: Int,
        val siteRequests: Int,
    )

    private fun server(response: (RecordedRequest) -> MockResponse) =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) = response(request)
                }
            start()
        }

    /**
     * Sends a request per path, all at once, through one source to a site that challenges
     * everything. The solver answers with [page] for the path it was asked for, and holds its
     * first answer until every request has been challenged, so that they share that solve.
     */
    private fun run(
        vararg paths: String,
        status: Int = 200,
        configure: Request.Builder.() -> Unit = {},
        page: (String) -> String,
    ): Run {
        val siteRequests = AtomicInteger()
        val challenged = CountDownLatch(paths.size)
        val solved = Collections.synchronizedList(mutableListOf<String>())
        val solving = AtomicInteger()
        val solvingAtOnce = AtomicInteger()
        val site =
            server {
                siteRequests.incrementAndGet()
                challenged.countDown()
                MockResponse
                    .Builder()
                    .code(403)
                    .addHeader("cf-mitigated", "challenge")
                    .body("challenge")
                    .build()
            }
        val solver =
            server { request ->
                solvingAtOnce.accumulateAndGet(solving.incrementAndGet(), ::maxOf)
                val asked =
                    Json
                        .parseToJsonElement(request.body!!.utf8())
                        .jsonObject
                        .getValue("url")
                        .jsonPrimitive.content
                val path = "/" + asked.substringAfterLast('/')
                solved += path
                if (solved.size == 1) {
                    challenged.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    // Time for the other challenged responses to reach the solver client.
                    Thread.sleep(SETTLE_MILLIS)
                }
                val answer =
                    buildJsonObject {
                        put("status", "ok")
                        put(
                            "solution",
                            buildJsonObject {
                                put("status", status)
                                put("response", page(path))
                            },
                        )
                    }
                solving.decrementAndGet()
                MockResponse.Builder().body(answer.toString()).build()
            }
        site.use {
            solver.use {
                val client = sourceClient(solver.url("/").toString())
                val executor = Executors.newFixedThreadPool(paths.size)
                try {
                    val answers =
                        paths
                            .map { path ->
                                executor.submit<Answer> {
                                    val request =
                                        Request
                                            .Builder()
                                            .url(site.url(path))
                                            .apply(configure)
                                            .build()
                                    client.newCall(request).execute().use {
                                        Answer(it.code, it.header("Content-Type"), it.body.string())
                                    }
                                }
                            }.map { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }
                    return Run(answers, solved.toList(), solvingAtOnce.get(), siteRequests.get())
                } finally {
                    executor.shutdownNow()
                }
            }
        }
    }

    private fun sourceClient(solverUrl: String): OkHttpClient {
        val store = FileIntegrationsStore(dir)
        store.putSolver(
            SolverSettings("s", "Solver", SolverSettings.Type.FLARESOLVERR, solverUrl, asResponseFallback = true),
        )
        store.putProfile(ProfileSettings(id = "p", name = "P", solverId = "s"))
        store.assign(1, "p")
        val networks =
            SourceNetworks(
                ProfileResolver(store, SecretBox.load(dir.resolve("secret.key"), null)),
                dir.resolve("cookies"),
                SolverClient(OkHttpClient()),
            )
        return networks.forSource(1).client
    }

    private fun fetch(
        page: String,
        status: Int = 200,
    ) = run("/api", status = status) { page }.answers.single()

    @Test
    fun `JSON is unwrapped and typed as JSON`() {
        assertEquals(Answer(200, JSON_TYPE, json), fetch(viewerPage(json)))
    }

    @Test
    fun `an HTML page is passed through`() {
        val page = htmlPage(json)
        assertEquals(Answer(200, HTML_TYPE, page), fetch(page))
    }

    @Test
    fun `an unwrapped body keeps the solver's error status`() {
        assertEquals(Answer(404, JSON_TYPE, json), fetch(viewerPage(json), status = 404))
    }

    @Test
    fun `a page passed through is answered with 200`() {
        val page = htmlPage(json)
        assertEquals(Answer(200, HTML_TYPE, page), fetch(page, status = 404))
    }

    @Test
    fun `another method than GET gets the challenge response`() {
        val run = run("/api", configure = { post("q".toRequestBody()) }) { viewerPage(json) }

        assertEquals(403, run.answers.single().code)
        assertEquals("challenge", run.answers.single().body)
        // The request and its replay with the clearance.
        assertEquals(2, run.siteRequests)
        assertEquals(listOf("/api"), run.solved)
    }

    @Test
    fun `parallel requests for different URLs each get their own JSON`() {
        val run = run("/1", "/2", "/3") { viewerPage("""{"page":"$it"}""") }

        assertEquals(listOf("/1", "/2", "/3").map { """{"page":"$it"}""" }, run.answers.map { it.body })
        assertEquals(listOf("/1", "/2", "/3"), run.solved.sorted())
        assertEquals(1, run.solvingAtOnce)
    }

    @Test
    fun `parallel requests for different URLs each get their own HTML`() {
        val run = run("/1", "/2", "/3") { htmlPage(it) }

        assertEquals(listOf("/1", "/2", "/3").map(::htmlPage), run.answers.map { it.body })
        assertEquals(listOf("/1", "/2", "/3"), run.solved.sorted())
        assertEquals(1, run.solvingAtOnce)
    }

    @Test
    fun `parallel requests for one URL share its solve`() {
        val run = run("/api", "/api") { viewerPage(json) }

        assertEquals(listOf(json, json), run.answers.map { it.body })
        assertEquals(listOf("/api"), run.solved)
    }

    private companion object {
        const val JSON_TYPE = "application/json; charset=utf-8"
        const val HTML_TYPE = "text/html; charset=utf-8"
        const val WAIT_SECONDS = 30L
        const val SETTLE_MILLIS = 500L
    }
}
