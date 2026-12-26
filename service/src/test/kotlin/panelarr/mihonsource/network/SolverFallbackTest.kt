// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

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
import kotlin.test.Test
import kotlin.test.assertEquals

/** The answer built from the solver's page, when the site still challenges after solving. */
class SolverFallbackTest {
    @TempDir
    lateinit var dir: Path

    private val json = """{"a":1}"""
    private val viewerPage =
        """<html><head><meta name="color-scheme" content="light dark"><meta charset="utf-8"></head>""" +
            """<body><pre>$json</pre><div class="json-formatter-container"></div></body></html>"""

    private fun server(response: () -> MockResponse) =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) = response()
                }
            start()
        }

    /** Fetches through a source whose solver answers with [page]; returns the Content-Type and body. */
    private fun fetch(
        page: String,
        configure: Request.Builder.() -> Unit = {},
    ): Pair<String?, String> {
        val site =
            server {
                MockResponse
                    .Builder()
                    .code(403)
                    .addHeader("cf-mitigated", "challenge")
                    .build()
            }
        val escaped = page.replace("\\", "\\\\").replace("\"", "\\\"")
        val solver =
            server {
                MockResponse.Builder().body("""{"status":"ok","solution":{"status":200,"response":"$escaped"}}""").build()
            }
        site.use {
            solver.use {
                val store = FileIntegrationsStore(dir)
                store.putSolver(
                    SolverSettings(
                        "s",
                        "Solver",
                        SolverSettings.Type.FLARESOLVERR,
                        solver.url("/").toString(),
                        asResponseFallback = true,
                    ),
                )
                store.putProfile(ProfileSettings(id = "p", name = "P", solverId = "s"))
                store.assign(1, "p")
                val networks =
                    SourceNetworks(
                        ProfileResolver(store, SecretBox.load(dir.resolve("secret.key"), null)),
                        dir.resolve("cookies"),
                        SolverClient(OkHttpClient()),
                    )
                val request =
                    Request
                        .Builder()
                        .url(site.url("/api"))
                        .apply(configure)
                        .build()
                return networks
                    .forSource(1)
                    .client
                    .newCall(request)
                    .execute()
                    .use { it.header("Content-Type") to it.body.string() }
            }
        }
    }

    @Test
    fun `JSON is unwrapped and typed as JSON`() {
        assertEquals("application/json; charset=utf-8" to json, fetch(viewerPage))
    }

    @Test
    fun `an HTML page is passed through`() {
        val page = """<html><head></head><body><pre>{"a":1}</pre></body></html>"""
        assertEquals("text/html; charset=utf-8" to page, fetch(page))
    }

    @Test
    fun `another method than GET doesn't get the solver's GET answer as JSON`() {
        assertEquals("text/html; charset=utf-8" to viewerPage, fetch(viewerPage) { post("q".toRequestBody()) })
    }
}
