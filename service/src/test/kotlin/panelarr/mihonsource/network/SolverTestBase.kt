// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import kotlinx.serialization.json.Json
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

/** A site and a solver in front of it, both fake, and the network of a source that uses the solver. */
abstract class SolverTestBase {
    @TempDir
    lateinit var dir: Path

    /** What the site answers a request with. */
    protected var site: (RecordedRequest) -> MockResponse = { ok("{}") }

    /** What the solver's browser shows for a path. */
    protected var page: (String) -> String = { viewerPage(REFUSAL) }
    protected var solverMessage = NOT_DETECTED
    protected var solverStatus = 200
    protected var beforeSolution: (String) -> Unit = {}

    protected val solved = Collections.synchronizedList(mutableListOf<String>())
    protected val siteServer = server { site(it) }
    protected val solverServer = server(::solve)
    protected var time = 0L
    protected val network by lazy { networks.forSource(1) }

    @AfterEach
    fun close() {
        siteServer.close()
        solverServer.close()
    }

    protected data class Answer(
        val code: Int,
        val body: String,
    )

    protected fun server(response: (RecordedRequest) -> MockResponse) =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) = response(request)
                }
            start()
        }

    protected fun solve(request: RecordedRequest): MockResponse {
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

    protected fun solverSettings(asResponseFallback: Boolean = true) =
        SolverSettings(
            "s",
            "Solver",
            SolverSettings.Type.FLARESOLVERR,
            solverServer.url("/").toString(),
            asResponseFallback = asResponseFallback,
        )

    protected val store by lazy { FileIntegrationsStore(dir) }

    protected val networks: SourceNetworks by lazy {
        store.putSolver(solverSettings())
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

    protected fun call(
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

    protected val post: Request.Builder.() -> Unit = { post("q".toRequestBody()) }

    /** Refusals that no error object gives away: the solver's copy, or the site's answer after the round. */
    protected fun unknownRefusals(): Map<String, () -> Unit> {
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

    protected val jsonOnly: Request.Builder.() -> Unit = { header("Accept", "application/json") }

    protected fun tryCall(path: String) = runCatching { call(path, configure = jsonOnly) }

    protected companion object {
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
