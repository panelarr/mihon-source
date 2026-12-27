// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.it

import io.grpc.StatusException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import panelarr.mihon.v1.testBrowserRequest
import panelarr.mihonsource.fixtures.FakeSite
import panelarr.mihonsource.fixtures.HeadlessChromium
import panelarr.mihonsource.fixtures.TestExtensions
import panelarr.mihonsource.fixtures.WebPages
import panelarr.source.v1.HealthStatus
import panelarr.source.v1.healthRequest
import panelarr.source.v1.listPagesRequest
import panelarr.source.v1.listSourcesRequest
import panelarr.source.v1.popularRequest
import java.net.ServerSocket
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Turning a real headless Chromium on, changing its address and turning it off, without a restart. */
class BrowserChangeChromiumTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `a real browser is turned on, moved to another address in the middle of a load, and turned off`() {
        val held = CountDownLatch(1)
        FakeSite().use { site ->
            System.setProperty("panelarr.testext.baseUrl", site.baseUrl)
            HeadlessChromium.start().use { chromium ->
                TestService(dir.resolve("data")).use { service ->
                    try {
                        run(service, site, chromium, held)
                    } finally {
                        held.countDown()
                        System.clearProperty("panelarr.testext.baseUrl")
                    }
                }
            }
        }
    }

    private fun run(
        service: TestService,
        site: FakeSite,
        chromium: HeadlessChromium,
        held: CountDownLatch,
    ) = runBlocking {
        service.install(TestExtensions.webview)
        val id =
            service.sources
                .listSources(listSourcesRequest {})
                .sourcesList
                .single()
                .id

        suspend fun popular(number: Int = 1) =
            service.sources.popular(
                popularRequest {
                    sourceId = id
                    page = number
                },
            )
        assertFailsWith<StatusException> { popular() }
        assertEquals(0, site.requests.size)

        service.app.browsers.apply(chromium.url)
        assertTrue(service.integrations.testBrowser(testBrowserRequest {}).ok)
        assertEquals(2, popular().seriesCount)
        // The reader page sets a cookie the source needs.
        val pages =
            service.sources.listPages(
                listPagesRequest {
                    sourceId = id
                    chapterKey = "web-1-1-c1"
                },
            )
        assertEquals(2, pages.pagesCount)

        // The site is slow to answer the next page.
        val asked = CountDownLatch(1)
        site.override = { request ->
            if (request.url.queryParameter("page") == "2") {
                asked.countDown()
                held.await(WAIT_SECONDS, TimeUnit.SECONDS)
                WebPages.respond(request)
            } else {
                null
            }
        }
        val running = async(Dispatchers.IO) { runCatching { popular(2) } }
        assertTrue(asked.await(WAIT_SECONDS, TimeUnit.SECONDS))
        val change = service.app.browsers.apply(chromium.url.replace("127.0.0.1", "localhost"))
        val error = withTimeout(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) { running.await() }.exceptionOrNull() as StatusException
        assertContains(error.status.description.orEmpty(), "during the call; try again")
        change.join()

        // At its new address, in new contexts: the source's cookie came along.
        assertEquals(2, popular().seriesCount)
        assertContains(
            site
                .requestsTo("/web/popular")
                .last()
                .headers["Cookie"]
                .orEmpty(),
            "reader_token=tok-web-1-1-c1",
        )
        assertTrue(service.integrations.testBrowser(testBrowserRequest {}).ok)

        val port = ServerSocket(0).use { it.localPort }
        service.app.browsers.apply("http://127.0.0.1:$port")
        assertEquals(HealthStatus.HEALTH_STATUS_DEGRADED, service.sources.health(healthRequest {}).status)
        assertContains(assertFailsWith<StatusException> { popular() }.status.description.orEmpty(), "unreachable")

        service.app.browsers.apply(null)
        assertEquals(HealthStatus.HEALTH_STATUS_SERVING, service.sources.health(healthRequest {}).status)
        assertContains(assertFailsWith<StatusException> { popular() }.status.description.orEmpty(), "isn't configured")
    }

    private companion object {
        /** Under the extension's own timeout of 30 s. */
        const val WAIT_SECONDS = 20L
    }
}
