// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.compat.AndroidHost
import panelarr.mihonsource.compat.SourceCaller
import panelarr.mihonsource.compat.SourceFinder
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.fixtures.FakeCdp
import panelarr.mihonsource.network.EffectiveProfile
import panelarr.mihonsource.network.FileCookieJar
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** Per-source browser contexts against a fake browser: contexts, proxies, user agents, cookies, limits. */
class SourceContextsTest {
    @TempDir
    lateinit var dir: Path

    private val fakes = mutableListOf<FakeCdp>()
    private val browsers = mutableListOf<CdpBrowser>()
    private val settings = ConcurrentHashMap<Long, WebViewSourceSettings>()
    private val views = mutableListOf<WebView>()

    @AfterEach
    fun tearDown() {
        views.forEach { view -> main { view.destroy() } }
        AndroidHost.webViewProvider = null
        AndroidHost.sourceFinder = null
        browsers.forEach { it.close() }
        fakes.forEach { it.close() }
    }

    /** A fake browser whose loads finish at once, except for URLs [held] keeps loading until told. */
    private fun fake(held: (String) -> Boolean = { false }): FakeCdp =
        FakeCdp().also { fake ->
            fakes += fake
            fake.after = { command ->
                val url = command.params["url"]?.jsonPrimitive?.content
                if (command.method == "Page.navigate" && url != null && !held(url)) {
                    listOf(
                        "Page.frameNavigated" to frame(url),
                        "Page.loadEventFired" to buildJsonObject { put("timestamp", JsonPrimitive(1)) },
                    )
                } else {
                    emptyList()
                }
            }
        }

    private fun frame(url: String) =
        buildJsonObject {
            put(
                "frame",
                buildJsonObject {
                    put("id", JsonPrimitive("frame"))
                    put("url", JsonPrimitive(url))
                },
            )
        }

    private fun provider(
        url: String,
        maxPages: Int = 4,
        loadTimeout: Duration = Duration.ofSeconds(5),
        idleTimeout: Duration = Duration.ofMinutes(5),
        candidates: List<Long> = emptyList(),
        onSourceUnknown: () -> Unit = {},
    ): CdpWebViewProvider {
        val config = WebViewConfig(url, maxPages = maxPages, loadTimeout = loadTimeout, idleTimeout = idleTimeout)
        val browser = CdpBrowser(config).also { browsers += it }
        val sources = WebViewSources { id -> settings[id] ?: fail("no settings for source $id") }
        return CdpWebViewProvider({ browser }, loadTimeout, sources, onSourceUnknown = onSourceUnknown, candidates = { candidates }).also {
            AndroidHost.webViewProvider = it
        }
    }

    private fun source(
        id: Long,
        proxy: EffectiveProfile.Proxy? = null,
        userAgent: (String) -> String = { "Source-$id-UA" },
    ): FileCookieJar {
        val jar = FileCookieJar(dir.resolve("cookies-$id.json"))
        settings[id] = WebViewSourceSettings(proxy, userAgent, jar)
        return jar
    }

    /** A WebView made while working for [sourceId], as an extension's call would make it. */
    private fun view(sourceId: Long?): Pair<WebView, Recorder> {
        val view = SourceCaller.with(sourceId) { WebView(AndroidHost.application) }
        val recorder = Recorder()
        view.webViewClient = recorder
        views += view
        return view to recorder
    }

    private class Recorder : WebViewClient() {
        val events = LinkedBlockingQueue<String>()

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
            events += "error ${error.errorCode} ${error.description}"
        }

        fun next(seconds: Long = 5): String = events.poll(seconds, TimeUnit.SECONDS) ?: fail("no callback within ${seconds}s")
    }

    private fun main(block: () -> Unit) {
        Handler(Looper.getMainLooper()).post(block)
    }

    private fun eventually(
        seconds: Long = 5,
        check: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!check()) {
            if (System.nanoTime() > deadline) fail("condition not met within ${seconds}s")
            Thread.sleep(20)
        }
    }

    private fun FakeCdp.contextsOfTargets(): List<String?> =
        sent("Target.createTarget").map {
            it.params["browserContextId"]?.jsonPrimitive?.content
        }

    @Test
    fun `views of one source share its context, and other sources get their own`() {
        val fake = fake()
        provider(fake.url)
        source(1)
        source(2)
        val (a1, r1) = view(1)
        val (a2, r2) = view(1)
        val (b, rb) = view(2)
        listOf(a1 to r1, a2 to r2, b to rb).forEach { (view, recorder) ->
            view.loadUrl("http://site.example/")
            assertEquals("finished http://site.example/", recorder.next())
        }
        val used = fake.contextsOfTargets()
        assertEquals(3, used.size)
        assertEquals(used[0], used[1], "both views of source 1 use one context")
        assertEquals(2, used.toSet().size, "source 2 has a context of its own")
        assertEquals(2, fake.sent("Target.createBrowserContext").size)

        // A source's context stays for its next views.
        main { a1.destroy() }
        Thread.sleep(SETTLE_MILLIS)
        assertEquals(0, fake.sent("Target.disposeBrowserContext").size)
    }

    @Test
    fun `a view whose source can't be told is refused with a reason, never loaded without the proxy`() {
        val fake = fake()
        provider(fake.url)
        val (view, recorder) = view(null)
        view.loadUrl("http://site.example/")
        assertContains(recorder.next(), "can't tell which source this WebView works for")
        assertEquals("finished http://site.example/", recorder.next())
        assertTrue(fake.sent("Target.createBrowserContext").isEmpty())
        assertTrue(fake.sent("Page.navigate").isEmpty())
    }

    @Test
    fun `a refused view is counted once, however often it loads and however many sources it may belong to`() {
        var refused = 0
        provider(fake().url, candidates = listOf(1, 2), onSourceUnknown = { refused++ })
        source(1)
        val (view, recorder) = view(null)
        repeat(2) {
            view.loadUrl("http://site.example/")
            assertContains(recorder.next(), "can't tell which source this WebView works for")
            assertEquals("finished http://site.example/", recorder.next())
        }
        val (known, events) = view(1)
        known.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", events.next())
        assertEquals(1, refused)
    }

    @Test
    fun `a refused view is noted for every source it may belong to`() {
        val provider = provider(fake().url, candidates = listOf(1, 2))
        val started = System.nanoTime()
        val (view, recorder) = view(null)
        view.loadUrl("http://site.example/")
        assertContains(recorder.next(), "can't tell which source this WebView works for")
        for (source in listOf(1L, 2L)) {
            assertContains(provider.refusals.since(source, started).orEmpty(), "can't tell which source")
        }
        assertNull(provider.refusals.since(3, started))
    }

    @Test
    fun `a view made on a thread the host doesn't know uses the source the finder names, on every thread`() {
        val fake = fake()
        provider(fake.url)
        source(1, proxy = EffectiveProfile.Proxy(java.net.Proxy.Type.HTTP, "proxy.example", 8080, null, null))
        AndroidHost.sourceFinder = SourceFinder { 1L }
        val (view, recorder) = view(null)
        AndroidHost.sourceFinder = null
        val callers = LinkedBlockingQueue<String>()
        view.addJavascriptInterface(CallerProbe(callers), "probe")
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", recorder.next())
        assertEquals(
            "http://proxy.example:8080",
            fake
                .sent("Target.createBrowserContext")
                .single()
                .params["proxyServer"]
                ?.jsonPrimitive
                ?.content,
        )
        // Extension code the view calls on a background thread works for the source too.
        val binding = fake.sent("Runtime.addBinding").first()
        fake.emit(
            "Runtime.bindingCalled",
            buildJsonObject {
                put("name", binding.params.getValue("name"))
                put("payload", JsonPrimitive("""{"m":"call","a":[]}"""))
            },
            binding.sessionId,
        )
        assertEquals("1", callers.poll(5, TimeUnit.SECONDS))
    }

    class CallerProbe(
        private val callers: LinkedBlockingQueue<String>,
    ) {
        @JavascriptInterface
        fun call() {
            callers += SourceCaller.current().toString()
        }
    }

    @Test
    fun `an open view's next load uses the proxy the source got meanwhile`() {
        val fake = fake()
        provider(fake.url)
        source(1)
        val (view, recorder) = view(1)
        view.loadUrl("http://site.example/direct")
        assertEquals("finished http://site.example/direct", recorder.next())

        val proxy = EffectiveProfile.Proxy(java.net.Proxy.Type.HTTP, "proxy.example", 8080, null, null)
        settings[1] = settings.getValue(1).copy(proxy = proxy)
        view.loadUrl("http://site.example/proxied")
        assertEquals("finished http://site.example/proxied", recorder.next())
        val contexts = fake.sent("Target.createBrowserContext")
        assertEquals(listOf(null, "http://proxy.example:8080"), contexts.map { it.params["proxyServer"]?.jsonPrimitive?.content })
        val sessions = fake.sent("Page.navigate").map { it.sessionId }
        assertNotEquals(sessions[0], sessions[1], "the second load has a page of its own, in the new context")
    }

    @Test
    fun `a source's context uses its proxy, and a changed proxy gets a new context`() {
        val fake = fake()
        provider(fake.url)
        val proxy = EffectiveProfile.Proxy(java.net.Proxy.Type.HTTP, "proxy.example", 8080, null, null)
        source(1, proxy = proxy)
        val (view, recorder) = view(1)
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", recorder.next())
        val created = fake.sent("Target.createBrowserContext")
        assertEquals(
            "http://proxy.example:8080",
            created
                .single()
                .params["proxyServer"]
                ?.jsonPrimitive
                ?.content,
        )

        // The profile switches proxies: the next page opens in a new context, created with the new one.
        settings[1] = settings.getValue(1).copy(proxy = proxy.copy(type = java.net.Proxy.Type.SOCKS, port = 1080))
        main { view.destroy() }
        val (next, nextRecorder) = view(1)
        next.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", nextRecorder.next())
        assertEquals(
            listOf("http://proxy.example:8080", "socks5://proxy.example:1080"),
            fake.sent("Target.createBrowserContext").map { it.params["proxyServer"]?.jsonPrimitive?.content },
        )
        // Context keys never carry the proxy's address.
        assertTrue(browsers.single().contextInfo.none { "proxy.example" in it.key })
    }

    @Test
    fun `a SOCKS proxy with a password fails the load with a reason, as the browser can't use one`() {
        val fake = fake()
        provider(fake.url)
        source(1, proxy = EffectiveProfile.Proxy(java.net.Proxy.Type.SOCKS, "proxy.example", 1080, "user", "secret"))
        val (view, recorder) = view(1)
        view.loadUrl("http://site.example/")
        val error = recorder.next()
        assertContains(error, "SOCKS proxy that needs a username and password")
        assertEquals(0, fake.sent("Target.createTarget").size)
    }

    @Test
    fun `proxy credentials answer the proxy's challenge once, and nothing else's`() {
        val fake = fake()
        provider(fake.url)
        source(1, proxy = EffectiveProfile.Proxy(java.net.Proxy.Type.HTTP, "proxy.example", 8080, "user", "secret"))
        val (view, recorder) = view(1)
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", recorder.next())
        val enable = fake.sent("Fetch.enable").single()
        assertEquals("true", enable.params["handleAuthRequests"]?.jsonPrimitive?.content)
        val session = enable.sessionId

        fun challenge(
            id: String,
            source: String,
        ) = fake.emit(
            "Fetch.authRequired",
            buildJsonObject {
                put("requestId", JsonPrimitive(id))
                put("authChallenge", buildJsonObject { put("source", JsonPrimitive(source)) })
            },
            session,
        )

        challenge("r1", "Proxy")
        eventually { fake.sent("Fetch.continueWithAuth").size == 1 }
        // Asked again for the same request: the credentials were refused, so give up rather than loop.
        challenge("r1", "Proxy")
        // Each answer is sent from its own coroutine, so wait for the second before asking about r2: the order is then fixed.
        eventually { fake.sent("Fetch.continueWithAuth").size == 2 }
        challenge("r2", "Server")
        eventually { fake.sent("Fetch.continueWithAuth").size == 3 }
        val answers =
            fake.sent("Fetch.continueWithAuth").map {
                val response = it.params.getValue("authChallengeResponse").jsonObject
                "${it.params.getValue("requestId").jsonPrimitive.content} ${response.getValue("response").jsonPrimitive.content} " +
                    (response["username"]?.jsonPrimitive?.content ?: "-")
            }
        assertEquals(listOf("r1 ProvideCredentials user", "r1 CancelAuth -", "r2 CancelAuth -"), answers)
    }

    @Test
    fun `a page that fails during a load takes the load along`() {
        val fake = fake()
        provider(fake.url)
        source(1, userAgent = { host -> if (host == "broken.example") error("no agent") else "Source-UA" })
        val (view, recorder) = view(1)

        view.loadUrl("http://broken.example/")

        assertContains(recorder.next(), "the WebView failed")
        assertEquals("finished http://broken.example/", recorder.next())
        view.loadUrl("http://site.example/after")
        assertEquals("finished http://site.example/after", recorder.next())
    }

    @Test
    fun `a view uses the source's user agent unless the extension sets its own`() {
        val fake = fake()
        provider(fake.url)
        source(1, userAgent = { host -> "Source-UA for $host" })
        val (view, recorder) = view(1)
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", recorder.next())
        view.settings.userAgentString = "Extension-UA"
        view.loadUrl("http://site.example/again")
        assertEquals("finished http://site.example/again", recorder.next())
        assertEquals(
            listOf("Source-UA for site.example", "Extension-UA"),
            fake.sent("Emulation.setUserAgentOverride").map {
                it.params
                    .getValue("userAgent")
                    .jsonPrimitive.content
            },
        )
    }

    @Test
    fun `cookies go from the source's jar into its context before a load, and back after`() {
        val fake = fake()
        fake.handler = { command ->
            if (command.method == "Storage.getCookies") {
                FakeCdp.Result(
                    buildJsonObject {
                        put(
                            "cookies",
                            JsonArray(
                                listOf(
                                    buildJsonObject {
                                        put("name", JsonPrimitive("clearance"))
                                        put("value", JsonPrimitive("from-page"))
                                        put("domain", JsonPrimitive(".site.example"))
                                        put("path", JsonPrimitive("/"))
                                        put("session", JsonPrimitive(true))
                                    },
                                ),
                            ),
                        )
                    },
                )
            } else {
                null
            }
        }
        provider(fake.url)
        val jar = source(1)
        jar.merge(listOf(Cookie.parse("http://site.example/".toHttpUrl(), "login=from-jar; Path=/")!!))
        val (view, recorder) = view(1)
        view.loadUrl("http://site.example/page")
        assertEquals("finished http://site.example/page", recorder.next())

        val set = fake.sent("Storage.setCookies").first()
        val context = fake.contextsOfTargets().single()
        assertEquals(context, set.params["browserContextId"]?.jsonPrimitive?.content)
        val pushed = (set.params.getValue("cookies") as JsonArray).single().jsonObject
        assertEquals("login", pushed.getValue("name").jsonPrimitive.content)
        assertEquals("http://site.example/", pushed.getValue("url").jsonPrimitive.content)
        assertNull(pushed["domain"], "a host-only cookie stays host-only")
        assertTrue(fake.sent("Storage.getCookies").all { it.params["browserContextId"]?.jsonPrimitive?.content == context })
        // The page's cookie reached the jar, so the source's HTTP client sends it.
        val sent = jar.loadForRequest("http://www.site.example/".toHttpUrl()).associate { it.name to it.value }
        assertEquals(mapOf("clearance" to "from-page"), sent)
    }

    @Test
    fun `loads of one host in one source take turns, other hosts and sources don't wait`() {
        val fake = fake(held = { it.endsWith("/held") })
        provider(fake.url)
        source(1)
        source(2)
        val (first, firstRecorder) = view(1)
        first.loadUrl("http://site.example/held")
        eventually { fake.sent("Page.navigate").size == 1 }

        val (second, secondRecorder) = view(1)
        second.loadUrl("http://site.example/second")
        val (other, otherRecorder) = view(1)
        other.loadUrl("http://other.example/")
        val (elsewhere, elsewhereRecorder) = view(2)
        elsewhere.loadUrl("http://site.example/elsewhere")
        assertEquals("finished http://other.example/", otherRecorder.next())
        assertEquals("finished http://site.example/elsewhere", elsewhereRecorder.next())
        Thread.sleep(SETTLE_MILLIS)
        assertNull(secondRecorder.events.poll(), "the second load of the host waits for the first")
        assertTrue(
            fake.sent("Page.navigate").none {
                it.params
                    .getValue("url")
                    .jsonPrimitive.content
                    .endsWith("/second")
            },
        )

        val held = fake.sent("Page.navigate").first()
        fake.emit("Page.frameNavigated", frame("http://site.example/held"), held.sessionId)
        fake.emit("Page.loadEventFired", buildJsonObject { put("timestamp", JsonPrimitive(1)) }, held.sessionId)
        assertEquals("finished http://site.example/held", firstRecorder.next())
        assertEquals("finished http://site.example/second", secondRecorder.next())
    }

    @Test
    fun `loads waiting for a host's turn hold no page, so another source gets one`() {
        val fake = fake(held = { it.startsWith("http://dead.example/") })
        provider(fake.url, maxPages = 2)
        source(1)
        source(2)
        val (first, _) = view(1)
        first.loadUrl("http://dead.example/1")
        eventually { fake.sent("Page.navigate").size == 1 }
        // One view that never had a page, and one that has the second page open.
        val (open, openRecorder) = view(1)
        open.loadUrl("http://site.example/open")
        assertEquals("finished http://site.example/open", openRecorder.next())
        open.loadUrl("http://dead.example/2")
        val (waiting, waitingRecorder) = view(1)
        waiting.loadUrl("http://dead.example/3")

        val (healthy, healthyRecorder) = view(2)
        healthy.loadUrl("http://site.example/healthy")
        assertEquals("finished http://site.example/healthy", healthyRecorder.next(2))

        // A load that replaces a waiting one doesn't wait for the dead host.
        main { healthy.destroy() }
        waiting.loadUrl("http://site.example/instead")
        assertEquals("finished http://site.example/instead", waitingRecorder.next(2))
        assertEquals(
            1,
            fake.sent("Page.navigate").count {
                "dead.example" in
                    it.params
                        .getValue("url")
                        .jsonPrimitive.content
            },
        )
    }

    @Test
    fun `a cookie file that can't be written doesn't keep callbacks from the extension`() {
        val fake = fake()
        fake.handler = { command ->
            if (command.method == "Storage.getCookies") FakeCdp.Result(cookies("clearance" to "from-page")) else null
        }
        provider(fake.url)
        val parent = dir.resolve("blocked")
        val jar = FileCookieJar(parent.resolve("cookies.json"))
        // A file where the jar's directory should be: every write fails.
        Files.writeString(parent, "")
        settings[1] = WebViewSourceSettings(null, { "UA" }, jar)
        val (view, recorder) = view(1)
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", recorder.next())
        val result = LinkedBlockingQueue<String>()
        view.evaluateJavascript("1") { result += it }
        assertNotNull(result.poll(5, TimeUnit.SECONDS), "the script's callback came")
        // The source goes on with the cookie in memory.
        assertEquals(listOf("from-page"), jar.all().map { it.value })
    }

    private fun cookies(vararg values: Pair<String, String>) =
        buildJsonObject {
            put(
                "cookies",
                JsonArray(
                    values.map { (name, value) ->
                        buildJsonObject {
                            put("name", JsonPrimitive(name))
                            put("value", JsonPrimitive(value))
                            put("domain", JsonPrimitive("site.example"))
                            put("path", JsonPrimitive("/"))
                            put("session", JsonPrimitive(true))
                        }
                    },
                ),
            )
        }

    @Test
    fun `after a clear an open view moves to a new context, and the old one writes nothing back`() {
        val fake = fake()
        var renewed = false
        fake.handler = { command ->
            if (command.method == "Storage.getCookies" && renewed) FakeCdp.Result(cookies("session" to "renewed")) else null
        }
        provider(fake.url)
        val jar = source(1)
        jar.merge(listOf(Cookie.parse("http://site.example/".toHttpUrl(), "session=old")!!))
        val (view, recorder) = view(1)
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", recorder.next())
        val pushed = fake.sent("Storage.setCookies").size
        assertTrue(pushed > 0)

        jar.erase()
        // The page still open renews the cookie it holds.
        renewed = true
        val result = LinkedBlockingQueue<String>()
        view.evaluateJavascript("1") { result += it }
        assertNotNull(result.poll(5, TimeUnit.SECONDS))
        assertTrue(jar.all().isEmpty())

        renewed = false
        view.loadUrl("http://site.example/next")
        assertEquals("finished http://site.example/next", recorder.next())
        val contexts = fake.contextsOfTargets()
        assertEquals(2, contexts.size)
        assertNotEquals(contexts[0], contexts[1])
        assertEquals(pushed, fake.sent("Storage.setCookies").size, "the new context got no cookie")
        assertTrue(jar.all().isEmpty())
    }

    @Test
    fun `a context whose creation was cancelled is still closed when idle`() {
        val fake = fake()
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        fake.handler = { command ->
            if (command.method == "Target.createBrowserContext") {
                asked.countDown()
                answer.await(5, TimeUnit.SECONDS)
            }
            null
        }
        provider(fake.url, idleTimeout = Duration.ofSeconds(1))
        source(1)
        val (view, _) = view(1)
        view.loadUrl("http://site.example/")
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        view.destroy()
        answer.countDown()
        eventually(seconds = 10) { fake.sent("Target.disposeBrowserContext").size == 1 && fake.contexts.isEmpty() }
        assertTrue(fake.sent("Target.createTarget").isEmpty())
    }

    @Test
    fun `pages are capped across sources, and a page given back lets the next source in`() {
        val fake = fake()
        provider(fake.url, maxPages = 1)
        source(1)
        source(2)
        val (a, ra) = view(1)
        a.loadUrl("http://site.example/a")
        assertEquals("finished http://site.example/a", ra.next())
        val (b, rb) = view(2)
        b.loadUrl("http://site.example/b")
        Thread.sleep(SETTLE_MILLIS)
        assertEquals(1, fake.sent("Target.createTarget").size, "source 2 waits for the only page")
        assertNull(rb.events.poll())
        main { a.destroy() }
        assertEquals("finished http://site.example/b", rb.next())
        assertEquals(1, browsers.single().openPages())
    }

    @Test
    fun `a load past the timeout fails cleanly, and the view goes on`() {
        val fake = fake(held = { it.endsWith("/slow") })
        val provider = provider(fake.url, loadTimeout = Duration.ofSeconds(1))
        source(1)
        val (view, recorder) = view(1)
        view.loadUrl("http://site.example/slow")
        val error = recorder.next()
        assertTrue(error.startsWith("error ${WebViewClient.ERROR_TIMEOUT} "), error)
        assertEquals("finished http://site.example/slow", recorder.next())
        assertTrue(fake.sent("Page.stopLoading").isNotEmpty())
        assertNull(provider.outages.since(1, 0), "a slow page isn't an unreachable browser")
        view.loadUrl("http://site.example/fast")
        assertEquals("finished http://site.example/fast", recorder.next())
        main { view.destroy() }
        eventually { browsers.single().openPages() == 0 }
    }

    @Test
    fun `an idle source context closes, and the next view opens a new one`() {
        val fake = fake()
        provider(fake.url, idleTimeout = Duration.ofSeconds(2))
        source(1)
        val (view, recorder) = view(1)
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", recorder.next())
        val browser = browsers.single()
        assertEquals(1, browser.openContexts())
        main { view.destroy() }
        eventually(seconds = 10) { fake.sent("Target.disposeBrowserContext").size == 1 }
        assertEquals(0, browser.openContexts())

        val (next, nextRecorder) = view(1)
        next.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", nextRecorder.next())
        val contexts = fake.contextsOfTargets()
        assertNotEquals(contexts[0], contexts[1])
    }

    @Test
    fun `an unreachable browser is noted for the source whose view found it`() {
        val port = ServerSocket(0).use { it.localPort }
        val provider = provider("http://127.0.0.1:$port")
        source(1)
        source(2)
        val before = System.nanoTime()
        val (view, recorder) = view(1)
        view.loadUrl("http://site.example/")
        val error = recorder.next()
        assertContains(error, "the browser service is unavailable")
        assertNotNull(provider.outages.since(1, before))
        assertNull(provider.outages.since(2, before))
        assertNull(provider.outages.since(1, System.nanoTime()), "only failures since a call started count for it")
    }

    private companion object {
        /** Long enough for a load that wrongly went ahead to show up. */
        const val SETTLE_MILLIS = 500L
    }
}
