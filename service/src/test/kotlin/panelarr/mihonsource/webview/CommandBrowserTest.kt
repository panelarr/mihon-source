// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import panelarr.mihonsource.compat.AndroidHost
import panelarr.mihonsource.compat.WebViewProvider
import panelarr.mihonsource.config.WebViewLimits
import panelarr.mihonsource.fixtures.FakeCdp
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Each command of a WebView belongs to the browser that was in use when it was asked for: only
 * that one runs it, and it fails only for what happened to that one. Each is answered once.
 */
class CommandBrowserTest {
    private val a = fake()
    private val b = fake()
    private val limits = WebViewLimits(loadTimeout = Duration.ofMinutes(5))
    private val holder = BrowserHolder(limits.at(a.url), limits)

    /** The callbacks of loads and scripts, in the order they came. */
    private val events = LinkedBlockingQueue<String>()

    /** What the extension does when it hears of a failed load, once. */
    @Volatile private var onError: () -> Unit = {}

    @AfterTest
    fun tearDown() {
        AndroidHost.webViewProvider = null
        holder.close()
        a.close()
        b.close()
    }

    private fun view(
        browsers: () -> CdpBrowser? = holder::current,
        main: (Runnable) -> Unit = Handler(Looper.getMainLooper())::post,
    ): WebView {
        AndroidHost.webViewProvider = WebViewProvider { CdpWebView(it, browsers, "test", limits.loadTimeout, main = main) }
        return WebView(AndroidHost.application).also { view ->
            view.webViewClient =
                object : WebViewClient() {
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
                        events += "error ${request.url} ${error.description}"
                        onError.also { onError = {} }()
                    }
                }
        }
    }

    @Test
    fun `what is asked for while a change is being made goes to the new browser`() {
        val view = view()
        view.loadUrl("$SITE/first")
        assertEquals("finished $SITE/first", next())
        // The new browser is in use already, but the old one's page isn't being taken away yet.
        holder.addListener {
            view.script("one")
            view.loadUrl("$SITE/after")
            view.script("two")
            // Time for the old page to take them, if it did.
            Thread.sleep(QUIET_MILLIS)
        }
        holder.apply(b.url)

        assertContains(next(), "error $SITE/first $UNAVAILABLE: the browser service was changed")
        assertEquals("finished $SITE/first", next())
        assertEquals("one \"evaluated: one\"", next())
        // The load runs beside the script after it, so which of the two is done first is open.
        assertEquals(setOf("finished $SITE/after", "two \"evaluated: two\""), setOf(next(), next()))
        assertNothingElse()
        assertEquals(listOf("$SITE/first"), a.asked())
        assertEquals(listOf("one", "$SITE/after", "two"), b.asked().sortedBy { it == "two" })
    }

    @Test
    fun `with the browser being turned off, what is asked for fails as without one`() {
        val view = view()
        view.loadUrl("$SITE/first")
        assertEquals("finished $SITE/first", next())
        holder.addListener {
            view.script("one")
            view.loadUrl("$SITE/after")
            Thread.sleep(QUIET_MILLIS)
        }
        holder.apply(null)

        assertContains(next(), "error $SITE/first $UNAVAILABLE")
        assertEquals("finished $SITE/first", next())
        assertEquals("one null", next())
        assertEquals("error $SITE/after ${WebView.MESSAGE_UNSUPPORTED}", next())
        assertEquals("finished $SITE/after", next())
        assertNothingElse()
        assertEquals(listOf("$SITE/first"), a.asked())
    }

    @Test
    fun `what was asked for before a change fails with it, in order, and never moves on`() {
        val view = view()
        whileNoThreadIsFree {
            view.loadUrl("$SITE/one")
            view.script("one")
            view.loadUrl("$SITE/two")
            holder.apply(b.url)
            view.loadUrl("$SITE/after")
        }

        for (load in listOf("one", "two")) {
            assertContains(next(), "error $SITE/$load $UNAVAILABLE: the browser service was changed")
            assertEquals("finished $SITE/$load", next())
            if (load == "one") assertEquals("one null", next())
        }
        assertEquals("finished $SITE/after", next())
        assertNothingElse()
        assertEquals(emptyList(), a.asked())
        assertEquals(listOf("$SITE/after"), b.asked())
    }

    @Test
    fun `commands asked for on two threads during a change keep the browsers' order`() {
        val pauseNext = AtomicBoolean()
        val paused = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val view =
            view(browsers = {
                holder.current.also {
                    if (pauseNext.compareAndSet(true, false)) {
                        paused.countDown()
                        resume.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    }
                }
            })
        view.loadUrl("$SITE/first")
        assertEquals("finished $SITE/first", next())
        // The first thread has seen the old browser, but not queued its script yet, when the browser changes.
        pauseNext.set(true)
        val before = thread { view.script("one") }
        assertTrue(paused.await(WAIT_SECONDS, TimeUnit.SECONDS))
        holder.apply(b.url)
        assertContains(next(), "error $SITE/first $UNAVAILABLE")
        assertEquals("finished $SITE/first", next())
        val after = thread { view.loadUrl("$SITE/after") }
        // Time for the load to overtake the script, if it could.
        after.join(QUIET_MILLIS)
        resume.countDown()
        listOf(before, after).forEach { it.join() }

        assertEquals("one null", next())
        assertEquals("finished $SITE/after", next())
        assertNothingElse()
        assertEquals(listOf("$SITE/first"), a.asked())
        assertEquals(listOf("$SITE/after"), b.asked())
    }

    @Test
    fun `a load asked for again as soon as its failure is heard goes to the browser in use by then`() {
        val port = ServerSocket(0).use { it.localPort }
        holder.apply("http://127.0.0.1:$port")
        // Callbacks run in place, so the retry is always asked for while the view still tells of the failure.
        val view = view(main = Runnable::run)
        onError = {
            holder.apply(b.url)
            view.loadUrl("$SITE/again")
        }
        view.loadUrl("$SITE/first")
        assertContains(next(), "can't reach the browser")
        assertEquals("finished $SITE/first", next())
        assertEquals("finished $SITE/again", next())
        assertNothingElse()
        assertEquals(listOf("$SITE/again"), b.asked())
    }

    @Test
    fun `a load asked for again as soon as its failure is heard is tried again in the same browser too`() {
        a.accepting = false
        val view = view(main = Runnable::run)
        onError = {
            a.accepting = true
            view.loadUrl("$SITE/again")
        }
        view.loadUrl("$SITE/first")
        assertContains(next(), "error $SITE/first $UNAVAILABLE")
        assertEquals("finished $SITE/first", next())
        assertEquals("finished $SITE/again", next())
        assertNothingElse()
    }

    @Test
    fun `a script whose new page loses the browser before it runs is answered`() {
        val view = view()
        view.addJavascriptInterface(Bridge(), "bridge")
        view.script("before")
        assertEquals("before \"evaluated: before\"", next())
        a.dropConnections()
        view.script("dropped")
        assertEquals("dropped null", next())
        // Until the page is gone, the next script may still be one of those it takes along.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (holder.current!!.holds > 0) {
            assertTrue(System.nanoTime() < deadline, "the page didn't end")
            Thread.sleep(5)
        }
        // The next page is lost while the interface is added to it, ahead of the script.
        a.handler = { command ->
            if (command.method == "Runtime.enable") {
                a.dropConnections()
                FakeCdp.Ignore
            } else {
                null
            }
        }
        view.script("lost")
        assertEquals("lost null", next())
        a.handler = { null }
        view.script("after")
        assertEquals("after \"evaluated: after\"", next())
        assertNothingElse()
    }

    private class Bridge {
        @JavascriptInterface
        fun call() = Unit
    }

    /** Runs [block] with every thread the views run on taken, so that nothing asked for is looked at before it's over. */
    private fun whileNoThreadIsFree(block: () -> Unit) {
        val release = CountDownLatch(1)
        val busy = CountDownLatch(WebViewDispatchers.CDP_THREADS)
        repeat(WebViewDispatchers.CDP_THREADS) {
            CoroutineScope(WebViewDispatchers.cdp).launch {
                busy.countDown()
                release.await()
            }
        }
        try {
            assertTrue(busy.await(WAIT_SECONDS, TimeUnit.SECONDS), "no thread was free to take")
            block()
        } finally {
            release.countDown()
        }
    }

    private fun WebView.script(name: String) = evaluateJavascript(name) { events += "$name $it" }

    private fun next(): String = events.poll(WAIT_SECONDS, TimeUnit.SECONDS) ?: fail("no callback within ${WAIT_SECONDS}s")

    private fun assertNothingElse() = assertNull(events.poll(QUIET_MILLIS, TimeUnit.MILLISECONDS), "answered twice")

    /** The loads and scripts the extension asked for that reached this browser, in order. */
    private fun FakeCdp.asked(): List<String> =
        commands
            .mapNotNull { (it.params["expression"] ?: it.params["url"])?.jsonPrimitive?.content }
            .filter { it.startsWith(SITE) || it == "one" || it == "two" }

    /** A fake browser whose loads finish at once. */
    private fun fake() =
        FakeCdp().also { fake ->
            fake.after = { command ->
                val url = command.params["url"]?.jsonPrimitive?.content
                if (command.method == "Page.navigate" && url != null) {
                    val frame =
                        buildJsonObject {
                            put("id", JsonPrimitive("frame"))
                            put("url", JsonPrimitive(url))
                        }
                    listOf(
                        "Page.frameNavigated" to buildJsonObject { put("frame", frame) },
                        "Page.loadEventFired" to buildJsonObject { put("timestamp", JsonPrimitive(1)) },
                    )
                } else {
                    emptyList()
                }
            }
        }

    private companion object {
        const val SITE = "http://site.example"
        const val UNAVAILABLE = "the browser service is unavailable"
        const val WAIT_SECONDS = 15L
        const val QUIET_MILLIS = 300L
    }
}
