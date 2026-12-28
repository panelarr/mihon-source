// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import mockwebserver3.MockResponse
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import panelarr.mihonsource.compat.AndroidHost
import panelarr.mihonsource.compat.WebViewProvider
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.fixtures.FakeSite
import panelarr.mihonsource.fixtures.HeadlessChromium
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

/** The WebView engine's page callbacks against a real headless Chromium and a local test site. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CdpWebViewChromiumTest {
    private lateinit var chromium: HeadlessChromium
    private lateinit var site: FakeSite
    private lateinit var browser: CdpBrowser

    @BeforeAll
    fun start() {
        chromium = HeadlessChromium.start()
        site = FakeSite()
        site.override = { request -> respond(request.url.encodedPath) }
        browser = CdpBrowser(WebViewConfig(chromium.url, loadTimeout = Duration.ofSeconds(30)))
    }

    @AfterAll
    fun stop() {
        if (::browser.isInitialized) browser.close()
        if (::site.isInitialized) site.close()
        if (::chromium.isInitialized) chromium.close()
    }

    @AfterEach
    fun tearDown() {
        AndroidHost.webViewProvider = null
    }

    private open class Recorder : WebViewClient() {
        val events = LinkedBlockingQueue<String>()

        override fun onPageStarted(
            view: WebView,
            url: String,
            favicon: Bitmap?,
        ) {
            events += "started $url"
        }

        override fun onPageFinished(
            view: WebView,
            url: String,
        ) {
            events += "finished $url"
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            events += "error ${request.url}"
        }

        fun next(): String = events.poll(LOAD_SECONDS, TimeUnit.SECONDS) ?: fail("no callback within ${LOAD_SECONDS}s")
    }

    @Test
    fun `a failed load reports the failed URL, and nothing for the page before it`() {
        AndroidHost.webViewProvider =
            WebViewProvider { CdpWebView(it, { browser }, "chromium-${it.hashCode()}", Duration.ofSeconds(LOAD_SECONDS)) }
        val view = WebView(AndroidHost.application)
        val recorder = Recorder()
        view.webViewClient = recorder
        val good = "${site.baseUrl}/a"
        // Nothing listens there, so the load fails and Chromium commits its own error page.
        val failed = "http://127.0.0.1:1/"
        try {
            view.loadUrl(good)
            assertEquals("started $good", recorder.next())
            assertEquals("finished $good", recorder.next())
            assertEquals("Page A", view.title)

            view.loadUrl(failed)
            assertEquals("error $failed", recorder.next())
            assertEquals("finished $failed", recorder.next())
            // The error page's load event isn't reported as the previous page finishing again.
            assertNull(recorder.events.poll(SETTLE_MILLIS, TimeUnit.MILLISECONDS))
            assertEquals(failed, view.url)
            assertEquals(failed, view.title)

            // The next load is reported again.
            view.loadUrl(good)
            assertEquals("started $good", recorder.next())
            assertEquals("finished $good", recorder.next())
            assertEquals(good, view.url)
        } finally {
            Handler(Looper.getMainLooper()).post { view.destroy() }
        }
    }

    /** A second load made while the first page is still loading that opens no page leaves that page to finish. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "javascript:void(0)",
            "/no-content",
            "/download",
            "intent://open#Intent;scheme=app;end",
            "/redirect",
        ],
    )
    fun `a page still loading finishes when the next load opens no page`(second: String) {
        val first = "${site.baseUrl}/slow"
        val recorder =
            loadFromOnPageStarted(first, if (second.startsWith('/')) "${site.baseUrl}$second" else second) { view ->
                assertEquals("started $first", view.next())
                assertEquals("finished $first", view.next())
            }
        assertNull(recorder.events.poll(SETTLE_MILLIS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a page still loading isn't reported once the next load opens a page`() {
        val first = "${site.baseUrl}/slow"
        val second = "${site.baseUrl}/a"
        val recorder =
            loadFromOnPageStarted(first, second) { view ->
                assertEquals("started $first", view.next())
                assertEquals("started $second", view.next())
                assertEquals("finished $second", view.next())
            }
        assertNull(recorder.events.poll(SETTLE_MILLIS, TimeUnit.MILLISECONDS))
    }

    /** Loads `first`, asks for `second` as soon as it starts, and hands the callbacks to [check]. */
    private fun loadFromOnPageStarted(
        first: String,
        second: String,
        check: (Recorder) -> Unit,
    ): Recorder {
        AndroidHost.webViewProvider =
            WebViewProvider { CdpWebView(it, { browser }, "chromium-${it.hashCode()}", Duration.ofSeconds(LOAD_SECONDS)) }
        val view = WebView(AndroidHost.application)
        val asked = AtomicBoolean()
        val recorder =
            object : Recorder() {
                override fun onPageStarted(
                    view: WebView,
                    url: String,
                    favicon: Bitmap?,
                ) {
                    super.onPageStarted(view, url, favicon)
                    if (asked.compareAndSet(false, true)) view.loadUrl(second)
                }

                // Also has interception on, which the overridden redirect needs.
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean = request.url.toString().endsWith(REDIRECT_TARGET)
            }
        view.webViewClient = recorder
        view.settings.javaScriptEnabled = true
        try {
            view.loadUrl(first)
            check(recorder)
        } finally {
            Handler(Looper.getMainLooper()).post { view.destroy() }
        }
        return recorder
    }

    private fun respond(path: String): MockResponse? {
        val response = MockResponse.Builder()
        when (path) {
            "/a" -> response.html("<html><head><title>Page A</title></head><body>a</body></html>")
            "/slow" -> response.html("""<html><body><img src="/late.png"></body></html>""")
            "/late.png" -> response.code(HTTP_NOT_FOUND).headersDelay(IMAGE_MILLIS, TimeUnit.MILLISECONDS)
            "/no-content" -> response.code(HTTP_NO_CONTENT)
            "/download" -> response.addHeader("Content-Disposition", "attachment; filename=file.bin").body("file")
            "/redirect" -> response.code(HTTP_FOUND).addHeader("Location", REDIRECT_TARGET)
            else -> return null
        }
        return response.build()
    }

    private fun MockResponse.Builder.html(body: String) = addHeader("Content-Type", "text/html; charset=utf-8").body(body)

    private companion object {
        const val LOAD_SECONDS = 30L
        const val REDIRECT_TARGET = "/redirect-target"
        const val HTTP_NO_CONTENT = 204
        const val HTTP_FOUND = 302
        const val HTTP_NOT_FOUND = 404

        /** How long the slow page's image takes: room for the second load to be asked for and answered. */
        const val IMAGE_MILLIS = 2000L

        /** Long enough for Chromium's error page to load and fire its events. */
        const val SETTLE_MILLIS = 1500L
    }
}
