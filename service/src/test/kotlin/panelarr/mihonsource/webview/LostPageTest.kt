// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import android.webkit.ValueCallback
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import panelarr.mihonsource.compat.AndroidHost
import panelarr.mihonsource.compat.WebViewProvider
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.fixtures.FakeCdp
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

/** What a view still waits for when its page is lost: everything is answered, once. */
class LostPageTest {
    private val fake = FakeCdp().apply { after = { emptyList() } }

    // Far longer than a test waits: nothing here may be answered by a time limit.
    private val config = WebViewConfig(fake.url, loadTimeout = Duration.ofSeconds(60))
    private val browser = CdpBrowser(config)
    private val seen = LinkedBlockingQueue<String>()

    @AfterEach
    fun tearDown() {
        AndroidHost.webViewProvider = null
        browser.close()
        fake.close()
    }

    private fun webView(create: (WebView) -> CdpWebView): WebView {
        AndroidHost.webViewProvider = WebViewProvider { create(it) }
        return WebView(AndroidHost.application).also { it.webViewClient = client() }
    }

    private fun webView(): WebView = webView { CdpWebView(it, { browser }, "lost", config.loadTimeout) }

    private fun client() =
        object : WebViewClient() {
            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                seen += "error ${request.url}"
            }
        }

    private fun WebView.script(name: String) = evaluateJavascript(name, ValueCallback { seen += "$name $it" })

    private fun next(): String = seen.poll(5, TimeUnit.SECONDS) ?: fail("no callback within 5s")

    private fun assertNothingMore() = assertNull(seen.poll(300, TimeUnit.MILLISECONDS))

    /** A view with a load the browser has accepted and never finishes. */
    private fun loading(): WebView {
        val view = webView()
        view.loadUrl(URL)
        awaitSent("Page.navigate")
        return view
    }

    private fun awaitSent(method: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (fake.sent(method).isEmpty()) {
            if (System.nanoTime() > deadline) fail("no $method within 5s")
            Thread.sleep(10)
        }
    }

    @Test
    fun `a load fails as soon as the connection drops`() {
        loading()
        // Until the browser's answer to the navigation has most likely arrived: then only the load event is missing.
        Thread.sleep(200)

        fake.dropConnections()

        assertEquals("error $URL", next())
        assertNothingMore()
    }

    @Test
    fun `a script asked for after the drop doesn't swallow the load's error`() {
        val view = loading()
        Thread.sleep(200)

        fake.dropConnections()
        view.script("late")

        // The script may be served by a new page, or be lost with the old one.
        val answers = listOf(next(), next())
        assertEquals(1, answers.count { it == "error $URL" }, answers.toString())
        assertEquals(1, answers.count { it.startsWith("late ") }, answers.toString())
        assertNothingMore()
    }

    @Test
    fun `a failure is noted only after everything it fails was asked for`() {
        lateinit var view: WebView
        val notes = AtomicInteger()
        val refusals =
            WebViewNotes {
                // Asked for while the first failure is noted: it isn't part of that failure.
                if (notes.incrementAndGet() == 1) view.script("second")
                System.nanoTime()
            }
        view =
            webView {
                CdpWebView(
                    it,
                    { browser },
                    "unknown",
                    config.loadTimeout,
                    unidentified = true,
                    mayBelongTo = listOf(1L),
                    refusals = refusals,
                )
            }

        view.script("first")

        assertEquals("first null", next())
        assertEquals("second null", next())
        assertEquals(2, notes.get(), "each script's failure has a note of its own, newer than the script")
    }

    private companion object {
        const val URL = "http://site.example/held"
    }
}
