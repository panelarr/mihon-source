// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import android.graphics.Bitmap
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import panelarr.mihonsource.compat.AndroidHost
import panelarr.mihonsource.compat.WebViewProvider
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.fixtures.FakeCdp
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** Which load a load event answers, when the page before it is still loading or a page moves on by itself. */
class StaleLoadEventTest {
    private val fake = FakeCdp()
    private val config = WebViewConfig(fake.url, loadTimeout = Duration.ofSeconds(60))
    private val browser = CdpBrowser(config)
    private val seen = LinkedBlockingQueue<String>()

    @AfterEach
    fun tearDown() {
        AndroidHost.webViewProvider = null
        browser.close()
        fake.close()
    }

    /** A view whose first page has committed but not finished loading, with `Page.navigate` then answered by [next]. */
    private fun viewStillLoading(next: (session: String) -> FakeCdp.Answer?): WebView {
        fake.after = { command ->
            if (command.method == "Page.navigate" && command.url == FIRST) listOf(navigated(FIRST)) else emptyList()
        }
        fake.handler = { command ->
            if (command.method == "Page.navigate" && command.url != FIRST) next(command.sessionId!!) else null
        }
        val started = CountDownLatch(1)
        AndroidHost.webViewProvider = WebViewProvider { CdpWebView(it, { browser }, "stale", config.loadTimeout) }
        val view = WebView(AndroidHost.application)
        view.webViewClient =
            object : WebViewClient() {
                override fun onPageStarted(
                    view: WebView,
                    url: String,
                    favicon: Bitmap?,
                ) = started.countDown()

                override fun onPageFinished(
                    view: WebView,
                    url: String,
                ) {
                    seen += "finished $url"
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    seen += "error ${request.url}"
                }
            }
        view.loadUrl(FIRST)
        assertTrue(started.await(5, TimeUnit.SECONDS), "the first page didn't start")
        return view
    }

    private val FakeCdp.Command.url: String? get() = params["url"]?.jsonPrimitive?.content

    private fun awaitNavigation(url: String): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            fake.sent("Page.navigate").firstOrNull { it.url == url }?.let { return it.sessionId!! }
            if (System.nanoTime() > deadline) fail("no navigation to $url within 5s")
            Thread.sleep(10)
        }
    }

    private fun next(): String = seen.poll(5, TimeUnit.SECONDS) ?: fail("no callback within 5s")

    private fun assertNothingMore() = assertNull(seen.poll(300, TimeUnit.MILLISECONDS))

    private fun navigated(
        url: String,
        loaderId: String? = null,
    ): Pair<String, JsonObject> =
        "Page.frameNavigated" to
            buildJsonObject {
                put(
                    "frame",
                    buildJsonObject {
                        put("id", JsonPrimitive("frame"))
                        put("url", JsonPrimitive(url))
                        loaderId?.let { put("loaderId", JsonPrimitive(it)) }
                    },
                )
            }

    private val loadFired = "Page.loadEventFired" to buildJsonObject { put("timestamp", JsonPrimitive(1)) }

    private fun emit(
        session: String,
        vararg events: Pair<String, JsonObject>,
    ) = events.forEach { (method, params) -> fake.emit(method, params, session) }

    private fun result(vararg fields: Pair<String, String>) =
        FakeCdp.Result(buildJsonObject { fields.forEach { (name, value) -> put(name, JsonPrimitive(value)) } })

    @Test
    fun `the load event of the page before, ahead of the navigation's answer, answers nothing`() {
        val view =
            viewStillLoading { session ->
                emit(session, loadFired)
                null
            }
        view.loadUrl(NEXT)
        val session = awaitNavigation(NEXT)
        assertNothingMore()

        emit(session, navigated(NEXT), loadFired)

        assertEquals("finished $NEXT", next())
        assertNothingMore()
    }

    @Test
    fun `the load event of the page before, behind the answer but ahead of the new document, answers nothing`() {
        val view = viewStillLoading { null }
        view.loadUrl(NEXT)
        val session = awaitNavigation(NEXT)

        emit(session, loadFired)
        assertNothingMore()
        emit(session, navigated(NEXT), loadFired)

        assertEquals("finished $NEXT", next())
        assertNothingMore()
    }

    @Test
    fun `after a navigation within the document, the document's load event still counts`() {
        val view = viewStillLoading { result("frameId" to "frame") }
        view.loadUrl("$FIRST#part")
        val session = awaitNavigation("$FIRST#part")

        emit(session, loadFired)

        assertEquals("finished $FIRST", next())
        assertNothingMore()
    }

    @Test
    fun `a page that moves on before it has loaded finishes where it ends up`() {
        val view = viewStillLoading { null }
        view.loadUrl(NEXT)
        val session = awaitNavigation(NEXT)

        emit(session, navigated(NEXT), navigated(OWN, "own"), loadFired)

        assertEquals("finished $OWN", next())
        assertNothingMore()
    }

    /** A javascript: URL, a 204, a download and an overridden redirect are all aborted navigations. */
    private val aborted get() = result("loaderId" to "never", "errorText" to "net::ERR_ABORTED")

    @Test
    fun `the page before still finishes when the next load opens no page`() {
        val view = viewStillLoading { aborted }
        view.loadUrl(NEXT)
        val session = awaitNavigation(NEXT)

        emit(session, loadFired)

        assertEquals("finished $FIRST", next())
        assertNothingMore()
    }

    @Test
    fun `the page before still finishes when its load event is ahead of the aborted answer`() {
        val view =
            viewStillLoading { session ->
                emit(session, loadFired)
                aborted
            }
        view.loadUrl(NEXT)

        assertEquals("finished $FIRST", next())
        assertNothingMore()
    }

    @Test
    fun `a page that moves on by itself instead of loading what was asked still finishes`() {
        val view = viewStillLoading { aborted }
        view.loadUrl(NEXT)
        val session = awaitNavigation(NEXT)

        emit(session, loadFired)
        assertEquals("finished $FIRST", next())
        emit(session, navigated(OWN, "own"), loadFired)

        assertEquals("finished $OWN", next())
        assertNothingMore()
    }

    private companion object {
        const val FIRST = "http://site.example/first"
        const val NEXT = "http://site.example/next"
        const val OWN = "http://site.example/own"
    }
}
