// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import android.webkit.ValueCallback
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.compat.AndroidHost
import panelarr.mihonsource.compat.SourceCaller
import panelarr.mihonsource.compat.WebViewProvider
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.fixtures.FakeCdp
import panelarr.mihonsource.network.FileCookieJar
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

/** A load is answered until the extension has heard of it, whatever cuts it short on the way there. */
class LoadAnswerTest {
    @TempDir
    lateinit var dir: Path

    private val fake = FakeCdp().apply { after = { emptyList() } }
    private val browsers = mutableListOf<CdpBrowser>()
    private val seen = LinkedBlockingQueue<String>()

    @AfterEach
    fun tearDown() {
        AndroidHost.webViewProvider = null
        browsers.forEach { it.close() }
        fake.close()
    }

    private fun browser(loadTimeout: Duration): CdpBrowser =
        CdpBrowser(WebViewConfig(fake.url, loadTimeout = loadTimeout)).also { browsers += it }

    // The load timeout is far longer than a test waits: nothing may be answered by a time limit unless the test says so.
    private fun webView(
        loadTimeout: Duration = Duration.ofSeconds(60),
        idleLimit: Duration = loadTimeout,
        client: WebViewClient = Recorder(),
    ): WebView {
        val browser = browser(loadTimeout)
        AndroidHost.webViewProvider =
            WebViewProvider { CdpWebView(it, { browser }, "answered", loadTimeout, idleLimit = idleLimit) }
        return WebView(AndroidHost.application).also { it.webViewClient = client }
    }

    /** A view of a source, whose user agent is asked for while a load is being prepared. */
    private fun sourceView(userAgent: (host: String) -> String): WebView {
        val loadTimeout = Duration.ofSeconds(60)
        val browser = browser(loadTimeout)
        val settings = WebViewSourceSettings(null, userAgent, FileCookieJar(dir.resolve("cookies.json")))
        AndroidHost.webViewProvider = CdpWebViewProvider({ browser }, loadTimeout, WebViewSources { settings })
        return SourceCaller.with(1L) { WebView(AndroidHost.application) }.also { it.webViewClient = Recorder() }
    }

    private open inner class Recorder : WebViewClient() {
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

    private fun WebView.script(name: String) = evaluateJavascript(name, ValueCallback { seen += "$name $it" })

    private fun next(): String = seen.poll(5, TimeUnit.SECONDS) ?: fail("no callback within 5s")

    private fun assertNothingMore() = assertNull(seen.poll(300, TimeUnit.MILLISECONDS))

    private fun awaitSent(
        method: String,
        matches: (FakeCdp.Command) -> Boolean = { true },
    ): FakeCdp.Command {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            fake.sent(method).firstOrNull(matches)?.let { return it }
            if (System.nanoTime() > deadline) fail("no $method within 5s")
            Thread.sleep(10)
        }
    }

    private val FakeCdp.Command.isTitle: Boolean get() = params["expression"]?.jsonPrimitive?.content == "document.title"

    private fun leaveTitleUnanswered() {
        fake.handler = { if (it.method == "Runtime.evaluate" && it.isTitle) FakeCdp.Ignore else null }
    }

    private fun loadEvents(url: String): List<Pair<String, JsonObject>> =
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

    /** Lets navigations fire their load events, except the one to [held]. */
    private fun loadAllBut(held: String? = null) {
        fake.after = { command ->
            val url = command.params["url"]?.jsonPrimitive?.content
            if (command.method == "Page.navigate" && url != null && url != held) loadEvents(url) else emptyList()
        }
    }

    @Test
    fun `a load cut off while its title is read gets an error`() {
        loadAllBut()
        leaveTitleUnanswered()
        webView().loadUrl(URL)
        awaitSent("Runtime.evaluate") { it.isTitle }

        fake.dropConnections()

        assertEquals("error $URL", next())
        assertEquals("finished $URL", next())
        assertNothingMore()
    }

    // Which side of the drop the navigation's own coroutine wakes on is a matter of chance, so more than once.
    @RepeatedTest(20)
    fun `a connection dropped right behind the load event leaves no load unanswered`() {
        fake.after = { command ->
            if (command.method == "Page.navigate") {
                loadEvents(URL).forEach { (method, params) -> fake.emit(method, params, command.sessionId) }
                fake.dropConnections()
            }
            emptyList()
        }

        webView().loadUrl(URL)

        assertEquals("error $URL", next())
        assertEquals("finished $URL", next())
        assertNothingMore()
    }

    @Test
    fun `a title that isn't answered in time counts as none, and the page stays for it`() {
        loadAllBut()
        leaveTitleUnanswered()
        // Idle long before the title times out.
        val view = webView(loadTimeout = Duration.ofSeconds(3), idleLimit = Duration.ofMillis(100))

        view.loadUrl(URL)

        assertEquals("finished $URL", next())
        assertNothingMore()
    }

    // Takes as long as a command may: half a minute.
    @Test
    fun `a load is answered once when the browser doesn't answer for its cookies`() {
        loadAllBut()
        fake.handler = { if (it.method == "Network.getCookies") FakeCdp.Ignore else null }

        webView().loadUrl(URL)

        assertEquals("finished $URL", seen.poll(45, TimeUnit.SECONDS))
        assertNothingMore()
    }

    @Test
    fun `what is asked for from inside a failed load's callback is served`() {
        loadAllBut(held = URL)
        val release = CountDownLatch(1)
        lateinit var view: WebView
        val client =
            object : Recorder() {
                // The page can't be given up while a request of its own is still being answered.
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? {
                    release.await(1, TimeUnit.SECONDS)
                    return null
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    super.onReceivedError(view, request, error)
                    if (request.url.toString() == URL) {
                        view.loadUrl(OTHER)
                        view.script("again")
                        release.countDown()
                    }
                }
            }
        view = webView(client = client)
        view.loadUrl(URL)
        val navigation = awaitSent("Page.navigate")
        fake.emit("Fetch.requestPaused", pausedImage(), navigation.sessionId)
        // Until the request has most likely reached the client, which then holds the page.
        Thread.sleep(200)

        fake.dropConnections()

        assertEquals("error $URL", next())
        assertEquals("finished $URL", next())
        assertEquals(setOf("finished $OTHER", "again \"evaluated: again\""), setOf(next(), next()))
        assertNothingMore()
    }

    private fun pausedImage() =
        buildJsonObject {
            put("requestId", JsonPrimitive("request"))
            put("frameId", JsonPrimitive("frame"))
            put("resourceType", JsonPrimitive("Image"))
            put(
                "request",
                buildJsonObject {
                    put("url", JsonPrimitive("$URL.png"))
                    put("method", JsonPrimitive("GET"))
                    put("headers", JsonObject(emptyMap()))
                },
            )
        }

    @Test
    fun `a script cut off with a load is answered after it`() {
        fake.handler = { if (it.method == "Runtime.evaluate") FakeCdp.Ignore else null }
        val preparing = CountDownLatch(1)
        // Holds the load before its navigation, so that the script is the first to hear of the drop.
        val view =
            sourceView {
                preparing.await(1, TimeUnit.SECONDS)
                "UA"
            }
        view.loadUrl(URL)
        view.script("behind")
        awaitSent("Runtime.evaluate")

        fake.dropConnections()

        assertEquals("error $URL", next())
        assertEquals("finished $URL", next())
        assertEquals("behind null", next())
        assertNothingMore()
    }

    @Test
    fun `a late load event of the page before doesn't answer the load being prepared`() {
        loadAllBut(held = URL)
        val release = CountDownLatch(1)
        val view =
            sourceView { host ->
                if (host == "next.example") {
                    val session = fake.sent("Page.navigate").first().sessionId
                    loadEvents(URL).forEach { (method, params) -> fake.emit(method, params, session) }
                    release.await(5, TimeUnit.SECONDS)
                }
                "UA"
            }
        view.loadUrl(URL)
        awaitSent("Page.navigate")
        view.loadUrl(NEXT)
        assertEquals("finished $URL", next())

        fake.dropConnections()
        release.countDown()

        assertEquals("error $NEXT", next())
        assertEquals("finished $NEXT", next())
        assertNothingMore()
    }

    private companion object {
        const val URL = "http://site.example/held"
        const val OTHER = "http://site.example/other"
        const val NEXT = "http://next.example/"
    }
}
