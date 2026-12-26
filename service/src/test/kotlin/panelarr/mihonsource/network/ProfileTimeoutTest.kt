// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.mihon.SourceErrors
import panelarr.mihonsource.secret.SecretBox
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A network profile's timeouts, applied to a source's client. */
class ProfileTimeoutTest {
    @TempDir
    lateinit var dir: Path

    private val site =
        server { request ->
            val answer = MockResponse.Builder()
            when (request.url.encodedPath) {
                "/slow" -> answer.headersDelay(SLOW_MILLIS, TimeUnit.MILLISECONDS).body("slow")
                "/slow-body" -> answer.bodyDelay(SLOW_MILLIS, TimeUnit.MILLISECONDS).body("slow")
                else -> answer.code(403).addHeader("cf-mitigated", "challenge").body("challenge")
            }.build()
        }

    private val solver =
        server {
            MockResponse
                .Builder()
                .headersDelay(SLOW_MILLIS, TimeUnit.MILLISECONDS)
                .body("""{"status":"ok","solution":{"status":200}}""")
                .build()
        }

    @AfterEach
    fun close() {
        site.close()
        solver.close()
    }

    private fun server(response: (RecordedRequest) -> MockResponse) =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) = response(request)
                }
            start()
        }

    private fun client(profile: ProfileSettings): OkHttpClient {
        val store = FileIntegrationsStore(dir)
        store.putSolver(SolverSettings("s", "Solver", SolverSettings.Type.FLARESOLVERR, solver.url("/").toString()))
        store.putProfile(profile)
        store.assign(1, profile.id)
        val networks =
            SourceNetworks(
                ProfileResolver(store, SecretBox.load(dir.resolve("secret.key"), null)),
                dir.resolve("cookies"),
                SolverClient(OkHttpClient()),
            )
        return networks.forSource(1).client
    }

    private fun profile(
        call: Long? = null,
        read: Long? = null,
        connect: Long? = null,
        solverId: String? = null,
    ) = ProfileSettings(
        id = "p",
        name = "P",
        solverId = solverId,
        callTimeoutMillis = call,
        readTimeoutMillis = read,
        connectTimeoutMillis = connect,
    )

    private fun OkHttpClient.get(path: String): String =
        newCall(Request.Builder().url(site.url(path)).build()).execute().use { it.body.string() }

    @Test
    fun `a slow answer ends at the profile's call timeout`() {
        val failure = assertFailsWith<InterruptedIOException> { client(profile(call = SHORT_MILLIS)).get("/slow") }

        assertEquals("timeout", failure.message)
    }

    @Test
    fun `the call timeout covers reading the body`() {
        assertFailsWith<IOException> { client(profile(call = SHORT_MILLIS)).get("/slow-body") }
    }

    @Test
    fun `an async call ends at the profile's call timeout`() {
        val result = CompletableFuture<Response>()
        client(profile(call = SHORT_MILLIS))
            .newCall(Request.Builder().url(site.url("/slow")).build())
            .enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        result.completeExceptionally(e)
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        result.complete(response)
                    }
                },
            )

        val failure = assertFailsWith<ExecutionException> { result.get(SLOW_MILLIS * 2, TimeUnit.MILLISECONDS) }

        assertIs<InterruptedIOException>(failure.cause)
    }

    @Test
    fun `a slow solve ends at the profile's call timeout`() {
        val client = client(profile(call = SHORT_MILLIS, solverId = "s"))

        assertFailsWith<InterruptedIOException> { client.get("/challenged") }
    }

    @Test
    fun `a slow read ends at the profile's read timeout`() {
        assertFailsWith<SocketTimeoutException> { client(profile(read = SHORT_MILLIS)).get("/slow") }
    }

    @Test
    fun `the profile's connect, read and write timeouts reach the connection`() {
        var seen = emptyList<Int>()
        val client =
            client(profile(read = SHORT_MILLIS, connect = SHORT_MILLIS * 2))
                .newBuilder()
                .addInterceptor { chain ->
                    seen = listOf(chain.connectTimeoutMillis(), chain.readTimeoutMillis(), chain.writeTimeoutMillis())
                    chain.proceed(chain.request())
                }.build()

        assertFailsWith<SocketTimeoutException> { client.get("/slow") }

        assertEquals(listOf(SHORT_MILLIS * 2, SHORT_MILLIS, SHORT_MILLIS).map { it.toInt() }, seen)
    }

    @Test
    fun `a call timeout reads as the source timing out, however the call broke off`() {
        val failures =
            listOf("/slow" to null, "/slow-body" to null, "/challenged" to "s").map { (path, solverId) ->
                assertFailsWith<IOException> { client(profile(call = SHORT_MILLIS, solverId = solverId)).get(path) }
            }

        failures.forEach { failure ->
            val status = SourceErrors.toStatus(failure, 1)
            assertEquals("the source timed out", status.status.description, failure.cause.toString())
            assertEquals("SOURCE_DOWN", SourceErrors.outcome(status))
            assertTrue(SourceErrors.transportFailed(failure), failure.cause.toString())
        }
    }

    @Test
    fun `a profile without timeouts leaves the client's own`() {
        val client = client(profile())

        assertEquals("slow", client.get("/slow"))
        assertFailsWith<InterruptedIOException> {
            client
                .newBuilder()
                .callTimeout(SHORT_MILLIS, TimeUnit.MILLISECONDS)
                .build()
                .get("/slow")
        }
    }

    private companion object {
        const val SHORT_MILLIS = 300L
        const val SLOW_MILLIS = 1_500L
    }
}
