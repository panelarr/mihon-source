// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.compat.AndroidHost
import panelarr.mihonsource.compat.SourceCaller
import panelarr.mihonsource.config.WebViewLimits
import panelarr.mihonsource.fixtures.FakeCdp
import panelarr.mihonsource.network.FileCookieJar
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Commands that already wait when the old browser's page goes around for its next one, though
 * that page is being taken away. The page is held inside a load while the browser changes and
 * the commands are queued, so that this happens every time.
 */
class BrowserHolderQueueTest {
    @TempDir
    lateinit var dir: Path

    private val a = fake()
    private val b = fake()
    private val limits = WebViewLimits(loadTimeout = Duration.ofMinutes(5))
    private val holder = BrowserHolder(limits.at(a.url), limits)

    /** Set, the next look at the source's settings waits for [release]. */
    private val holdNext = AtomicBoolean()
    private val held = CountDownLatch(1)
    private val release = CountDownLatch(1)

    /** The callbacks of loads and scripts, in the order they came. */
    private val events = LinkedBlockingQueue<String>()
    private lateinit var view: WebView

    @BeforeTest
    fun openPage() {
        val jar = FileCookieJar(dir.resolve("cookies.json"))
        val sources =
            WebViewSources {
                if (holdNext.compareAndSet(true, false)) {
                    held.countDown()
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS)
                }
                WebViewSourceSettings(null, { "UA" }, jar)
            }
        AndroidHost.webViewProvider = CdpWebViewProvider(holder::current, limits.loadTimeout, sources)
        view = SourceCaller.with(1) { WebView(AndroidHost.application) }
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
                }
            }
        view.loadUrl("http://site.example/first")
        assertEquals("finished http://site.example/first", next())
        // The page's next load stays in the old browser until the change.
        holdNext.set(true)
        view.loadUrl("http://site.example/before")
        assertTrue(held.await(WAIT_SECONDS, TimeUnit.SECONDS), "the page never got to the load")
    }

    @AfterTest
    fun tearDown() {
        release.countDown()
        AndroidHost.webViewProvider = null
        holder.close()
        a.close()
        b.close()
    }

    @Test
    fun `what was asked for after a change goes to the new browser, in order`() {
        val done = holder.apply(b.url)
        askForMore()
        release.countDown()

        val seen = List(5) { next() }
        assertContains(seen[0], "error http://site.example/before")
        assertEquals("finished http://site.example/before", seen[1])
        // The load runs beside the script after it, so which of the two is done first is open.
        assertEquals("one \"evaluated: one\"", seen[2])
        assertEquals(setOf("finished http://site.example/after", "two \"evaluated: two\""), seen.drop(3).toSet())
        done.awaitEnd()
        val asked = b.commands.mapNotNull { (it.params["expression"] ?: it.params["url"])?.jsonPrimitive?.content }
        val after = "http://site.example/after"
        assertEquals(listOf("one", "two"), asked.filter { it == "one" || it == "two" })
        assertTrue(asked.indexOf("one") < asked.indexOf(after), "out of order: $asked")
        assertNothingElse()
    }

    @Test
    fun `loads that waited since before a change fail with it, each once and in order`() {
        view.loadUrl("http://site.example/next")
        view.loadUrl("http://site.example/last")
        val done = holder.apply(b.url)
        release.countDown()
        for (load in listOf("before", "next", "last")) {
            assertContains(next(), "error http://site.example/$load the browser service is unavailable: the browser service was changed")
            assertEquals("finished http://site.example/$load", next())
        }
        assertNothingElse()
        done.awaitEnd()
        assertTrue(b.commands.isEmpty(), "the new browser was used: ${b.commands}")
    }

    @Test
    fun `with no browser to go to, each is answered once`() {
        val done = holder.apply(null)
        askForMore()
        release.countDown()
        assertEachFailed(WebView.MESSAGE_UNSUPPORTED)
        done.awaitEnd()
    }

    @Test
    fun `when the service stops first, each is answered once`() {
        holder.apply(b.url)
        askForMore()
        holder.close()
        release.countDown()
        assertEachFailed("the browser service is unavailable")
    }

    @Test
    fun `a view destroyed meanwhile asks the new browser for nothing`() {
        val done = holder.apply(b.url)
        askForMore()
        val destroyed = CountDownLatch(1)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            view.destroy()
            destroyed.countDown()
        }
        assertTrue(destroyed.await(WAIT_SECONDS, TimeUnit.SECONDS))
        release.countDown()
        done.awaitEnd()
        assertTrue(b.commands.isEmpty(), "the new browser was used: ${b.commands}")
    }

    private fun askForMore() {
        view.evaluateJavascript("one") { events += "one $it" }
        view.loadUrl("http://site.example/after")
        view.evaluateJavascript("two") { events += "two $it" }
    }

    /** The load the page was in, then everything asked for after it. */
    private fun assertEachFailed(why: String) {
        val seen = List(6) { next() }
        assertContains(seen[0], "error http://site.example/before")
        assertEquals("finished http://site.example/before", seen[1])
        assertEquals("one null", seen[2])
        assertContains(seen[3], "error http://site.example/after $why")
        assertEquals("finished http://site.example/after", seen[4])
        assertEquals("two null", seen[5])
        assertNothingElse()
    }

    private fun assertNothingElse() = assertEquals(null, events.poll(QUIET_MILLIS, TimeUnit.MILLISECONDS), "answered twice")

    private fun next(): String = events.poll(WAIT_SECONDS, TimeUnit.SECONDS) ?: fail("no callback within ${WAIT_SECONDS}s")

    private fun Job.awaitEnd() = runBlocking { withTimeout(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) { join() } }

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
        const val WAIT_SECONDS = 15L
        const val QUIET_MILLIS = 300L
    }
}
