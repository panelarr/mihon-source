// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.it

import com.google.rpc.ErrorInfo
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.protobuf.StatusProto
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.io.TempDir
import panelarr.mihon.v1.CheckStep
import panelarr.mihon.v1.checkSourcesRequest
import panelarr.mihon.v1.getBrowserRequest
import panelarr.mihon.v1.testBrowserRequest
import panelarr.mihonsource.compat.AndroidHost
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.fixtures.FakeCdp
import panelarr.mihonsource.fixtures.TestExtensions
import panelarr.source.v1.HealthStatus
import panelarr.source.v1.PopularResponse
import panelarr.source.v1.Source
import panelarr.source.v1.SourceCapability
import panelarr.source.v1.getSourceRequest
import panelarr.source.v1.healthRequest
import panelarr.source.v1.listSourcesRequest
import panelarr.source.v1.popularRequest
import java.net.ServerSocket
import java.nio.file.Path
import java.time.Duration
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/** The browser changes while the service runs: everything that depends on it follows, and running calls end with a clear error. */
class BrowserChangeTest {
    @TempDir
    lateinit var dir: Path

    private lateinit var a: FakeCdp
    private lateinit var b: FakeCdp
    private lateinit var service: TestService
    private lateinit var id: String

    @BeforeEach
    fun start() {
        a = site()
        b = site()
        System.setProperty("panelarr.testext.baseUrl", "http://site.example")
        // Results are cached, as in a real service.
        service = TestService(dir.resolve("data"), cacheTtls = mapOf("list" to Duration.ofMinutes(5)))
        service.install(TestExtensions.webview)
        id = runBlocking { service.sources.listSources(listSourcesRequest {}) }.sourcesList.single().id
    }

    @AfterEach
    fun stop() {
        service.close()
        a.close()
        b.close()
        System.clearProperty("panelarr.testext.baseUrl")
    }

    /** A fake browser that shows the test site's popular page, with nothing on it. */
    private fun site() =
        FakeCdp().also { fake ->
            fake.after = {
                if (it.method == "Page.navigate") {
                    loadEvents(
                        it.params
                            .getValue("url")
                            .jsonPrimitive.content,
                    )
                } else {
                    emptyList()
                }
            }
            fake.handler = { command ->
                if (command.params["expression"]?.jsonPrimitive?.content == "window.pageData") {
                    FakeCdp.Result(
                        buildJsonObject {
                            put(
                                "result",
                                buildJsonObject {
                                    put("type", JsonPrimitive("string"))
                                    put("value", JsonPrimitive("""{"items":[]}"""))
                                },
                            )
                        },
                    )
                } else {
                    null
                }
            }
        }

    private fun loadEvents(url: String) =
        listOf(
            "Page.frameNavigated" to
                buildJsonObject {
                    put(
                        "frame",
                        buildJsonObject {
                            put("id", JsonPrimitive("frame"))
                            put("url", JsonPrimitive(url))
                        },
                    )
                },
            "Page.loadEventFired" to buildJsonObject { put("timestamp", JsonPrimitive(1)) },
        )

    private suspend fun popular(number: Int = 1): PopularResponse =
        service.sources.popular(
            popularRequest {
                sourceId = id
                page = number
            },
        )

    private fun error(call: suspend () -> Unit) = assertFailsWith<StatusException> { runBlocking { call() } }

    private fun info(error: StatusException): ErrorInfo =
        StatusProto
            .fromThrowable(error)!!
            .detailsList
            .single { it.`is`(ErrorInfo::class.java) }
            .unpack(ErrorInfo::class.java)

    private fun assertChanged(error: StatusException) {
        assertEquals(Status.Code.UNAVAILABLE, error.status.code, error.toString())
        assertEquals("SOURCE_DOWN", info(error).reason)
        assertEquals("WEBVIEW_UNAVAILABLE", info(error).metadataMap["detail"])
        assertContains(error.status.description.orEmpty(), "changed or turned on or off during the call; try again")
    }

    private fun source(): Source = runBlocking { service.sources.getSource(getSourceRequest { sourceId = id }) }.source

    private fun health() = runBlocking { service.sources.health(healthRequest {}) }.status

    private fun metrics() = String(service.get("/metrics").body())

    private suspend fun check() =
        service.admin
            .checkSources(
                checkSourcesRequest {
                    sourceIds += id
                    steps += CheckStep.CHECK_STEP_POPULAR
                },
            ).resultsList
            .single()
            .stepsList
            .single()

    /** Starts [call] and returns once its page is loading in [fake], which won't finish it. */
    private suspend fun <T> kotlinx.coroutines.CoroutineScope.loading(
        fake: FakeCdp,
        call: suspend () -> T,
    ): Deferred<Result<T>> {
        fake.after = { emptyList() }
        val before = fake.sent("Page.navigate").size
        val running = async(Dispatchers.IO) { runCatching { call() } }
        withTimeout(WAIT_MILLIS) { while (fake.sent("Page.navigate").size == before) delay(5) }
        return running
    }

    /** Whether `CookieManager` is kept in each source's own jar, as it is only while there's a browser. */
    private fun cookiesPerSource() = AndroidHost.cookieStores!!.active()

    private fun assertOff() {
        assertFalse(cookiesPerSource())
        assertContains(source().capabilitiesList, SourceCapability.SOURCE_CAPABILITY_NEEDS_WEBVIEW)
        assertEquals(HealthStatus.HEALTH_STATUS_SERVING, health())
        assertFalse("mihon_webview_up" in metrics())
        assertFalse(runBlocking { service.integrations.getBrowser(getBrowserRequest {}) }.browser.configured)
        assertFailsWith<StatusException> { runBlocking { service.integrations.testBrowser(testBrowserRequest {}) } }
        // For good, as nothing changed during the call.
        val error = error { popular(OTHER_PAGE) }
        assertEquals("UNSUPPORTED", info(error).reason)
        assertContains(error.status.description.orEmpty(), "isn't configured")
    }

    @Test
    fun `capability, health, metrics, status, test and calls follow every change`() {
        assertOff()
        assertEquals("NEEDS_WEBVIEW", runBlocking { check() }.reason)
        assertEquals("NEEDS_WEBVIEW", source().health.reason)

        service.app.browsers.apply(a.url)
        assertTrue(cookiesPerSource())
        assertFalse(SourceCapability.SOURCE_CAPABILITY_NEEDS_WEBVIEW in source().capabilitiesList)
        assertFalse(source().hasHealth(), "the stored result is about a missing browser")
        assertEquals(HealthStatus.HEALTH_STATUS_SERVING, health())
        assertContains(metrics(), "mihon_webview_up 1.0")
        runBlocking { popular() }
        assertEquals(1, a.sent("Page.navigate").size)

        val port = ServerSocket(0).use { it.localPort }
        service.app.browsers.apply("http://127.0.0.1:$port")
        assertEquals(HealthStatus.HEALTH_STATUS_DEGRADED, health())
        assertContains(metrics(), "mihon_webview_up 0.0")
        val down = runBlocking { service.integrations.getBrowser(getBrowserRequest {}) }.browser
        assertTrue(down.configured && !down.up && down.address.endsWith(":$port"), down.toString())
        // Not cached from the browser before, and not blamed on the change that was over by then.
        val error = error { popular() }
        assertEquals("WEBVIEW_UNAVAILABLE", info(error).metadataMap["detail"])
        assertContains(error.status.description.orEmpty(), "unreachable")
        assertEquals("WEBVIEW_UNAVAILABLE", runBlocking { check() }.reason)
        assertEquals("WEBVIEW_UNAVAILABLE", source().health.reason)

        service.app.browsers.apply(b.url)
        assertFalse(source().hasHealth(), "the stored result is about another browser")
        assertEquals(HealthStatus.HEALTH_STATUS_SERVING, health())
        assertTrue(runBlocking { service.integrations.getBrowser(getBrowserRequest {}) }.browser.up)
        runBlocking { popular() }
        assertEquals(1, b.sent("Page.navigate").size)

        service.app.browsers.apply(null)
        assertOff()
    }

    @Test
    fun `a running call ends with an error that says to try again, and the next one uses the new browser`() =
        runBlocking {
            service.app.browsers.apply(a.url)
            val running = loading(a) { popular() }
            service.app.browsers.apply(b.url)
            // The same request: it must not join the call that's ending.
            assertEquals(0, popular().seriesCount)
            assertChanged(withTimeout(WAIT_MILLIS) { running.await() }.exceptionOrNull() as StatusException)
            assertEquals(1, a.sent("Page.navigate").size)
            assertEquals(1, b.sent("Page.navigate").size)

            // The same when it's turned off, though the next call then fails for good.
            val last = loading(b) { popular(OTHER_PAGE) }
            service.app.browsers.apply(null)
            assertChanged(withTimeout(WAIT_MILLIS) { last.await() }.exceptionOrNull() as StatusException)
            assertEquals("UNSUPPORTED", info(error { popular(OTHER_PAGE) }).reason)
        }

    @Test
    fun `a check the change interrupted isn't recorded as the source's health`() =
        runBlocking {
            service.app.browsers.apply(a.url)
            assertTrue(check().ok)
            val checkedAt = source().health.checkedAt
            val running = loading(a) { check() }
            service.app.browsers.apply(b.url)
            assertEquals("WEBVIEW_UNAVAILABLE", withTimeout(WAIT_MILLIS) { running.await() }.getOrThrow().reason)
            assertEquals(checkedAt, source().health.checkedAt)

            // Turned off, the source does need one.
            val last = loading(b) { check() }
            service.app.browsers.apply(null)
            assertEquals("NEEDS_WEBVIEW", withTimeout(WAIT_MILLIS) { last.await() }.getOrThrow().reason)
            assertEquals("NEEDS_WEBVIEW", source().health.reason)
        }

    @Test
    fun `a browser from the start can be turned off and on again`() {
        TestService(dir.resolve("other"), webView = WebViewConfig(a.url, loadTimeout = Duration.ofSeconds(30))).use { other ->
            val browser = other.app.webView
            other.app.browsers.apply(a.url)
            assertTrue(browser === other.app.webView, "the address from the environment is the same one")
            other.app.browsers.apply(null)
            assertEquals(null, other.app.webView)
            other.app.browsers.apply(b.url)
            assertEquals(Duration.ofSeconds(30), other.app.webView!!.loadTimeout, "the limits stay the environment's")
        }
    }

    /** Calls run while the browser changes at random moments: each must end soon, with a result or a reason that fits. */
    @RepeatedTest(15)
    fun `calls during changes at random moments`() =
        runBlocking(Dispatchers.IO) {
            val seed = Random.nextLong()
            val random = Random(seed)
            val port = ServerSocket(0).use { it.localPort }
            val calls =
                (1..CALLERS).map { caller ->
                    async {
                        (1..CALLS).map { call -> runCatching { withTimeout(WAIT_MILLIS) { popular(caller * PAGES + call) } } }
                    }
                }
            while (calls.any { it.isActive }) {
                service.app.browsers.apply(listOf(a.url, b.url, "http://127.0.0.1:$port", null).random(random))
                delay(random.nextLong(30))
            }
            calls.awaitAll().flatten().mapNotNull { it.exceptionOrNull() }.forEach { error ->
                if (error !is StatusException) fail("a call didn't end (seed $seed): $error")
                val info = info(error)
                val outcome = info.reason to info.metadataMap["detail"]
                assertTrue(
                    outcome == ("SOURCE_DOWN" to "WEBVIEW_UNAVAILABLE") || outcome == ("UNSUPPORTED" to null),
                    "$error $info (seed $seed)",
                )
            }
            service.app.browsers.apply(b.url)
            assertEquals(0, popular().seriesCount)
            service.app.browsers
                .apply(null)
                .join()
            // A connection left behind is rare: say which browser still has one and what it did last.
            // One that only ever "opened" was never used, so a connect outlived its browser.
            withTimeoutOrNull(WAIT_MILLIS) { while (a.openConnections + b.openConnections > 0) delay(5) }
                ?: fail(
                    "connections left open (seed $seed). First browser: [${a.describeConnections()}], " +
                        "second: [${b.describeConnections()}]\n" +
                        "Threads, to see whether the client or the fake browser missed the close:\n${threads()}",
                )
            assertTrue(a.targets.isEmpty() && b.targets.isEmpty(), "tabs left open (seed $seed)")
        }

    /** Every live thread's name and stack, for a connection left open: a client reader still running means the client missed the close. */
    private fun threads(): String =
        Thread.getAllStackTraces().entries.joinToString("\n") { (thread, frames) ->
            "\"${thread.name}\" ${thread.state}\n" + frames.joinToString("") { "    at $it\n" }
        }

    private companion object {
        /** Well under the extension's own timeout of 30 s. */
        const val WAIT_MILLIS = 15_000L

        /** A page no test caches. */
        const val OTHER_PAGE = 7
        const val CALLERS = 6
        const val CALLS = 10
        const val PAGES = 100
    }
}
