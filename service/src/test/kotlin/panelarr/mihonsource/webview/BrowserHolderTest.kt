// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import panelarr.mihonsource.compat.AndroidHost
import panelarr.mihonsource.compat.SourceCaller
import panelarr.mihonsource.config.WebViewLimits
import panelarr.mihonsource.fixtures.FakeCdp
import panelarr.mihonsource.metrics.Metrics
import panelarr.mihonsource.network.FileCookieJar
import java.net.ServerSocket
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/** Replacing the browser while WebViews use it, against two fake browsers. */
class BrowserHolderTest {
    @TempDir
    lateinit var dir: Path

    private val metrics = Metrics()
    private val fakes = CopyOnWriteArrayList<FakeCdp>()
    private val holders = mutableListOf<BrowserHolder>()
    private val jars = ConcurrentHashMap<Long, FileCookieJar>()

    @AfterEach
    fun tearDown() {
        AndroidHost.webViewProvider = null
        holders.forEach { it.close() }
        fakes.forEach { it.close() }
    }

    /** A fake browser whose loads finish at once, except for URLs that end in `held`. */
    private fun fake(): FakeCdp =
        FakeCdp().also { fake ->
            fakes += fake
            fake.after = { command ->
                val url = command.params["url"]?.jsonPrimitive?.content
                if (command.method == "Page.navigate" && url != null && !url.endsWith("held")) {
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

    /** Timeouts are far longer than any test waits, so that only the change itself can end what waits. */
    private fun holder(
        url: String?,
        limits: WebViewLimits = WebViewLimits(maxPages = 2, loadTimeout = Duration.ofMinutes(5)),
    ): Pair<BrowserHolder, CdpWebViewProvider> {
        val holder = BrowserHolder(url?.let(limits::at), limits, metrics).also { holders += it }
        val sources =
            WebViewSources { id ->
                WebViewSourceSettings(null, { "UA" }, jars.computeIfAbsent(id) { FileCookieJar(dir.resolve("$id.json")) })
            }
        val provider = CdpWebViewProvider(holder::current, limits.loadTimeout, sources)
        AndroidHost.webViewProvider = provider
        return holder to provider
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
            events += "error ${request.url} ${error.description}"
        }

        fun next(): String = events.poll(WAIT_SECONDS, TimeUnit.SECONDS) ?: fail("no callback within ${WAIT_SECONDS}s")
    }

    private fun view(sourceId: Long = 1): Pair<WebView, Recorder> {
        val recorder = Recorder()
        val view = SourceCaller.with(sourceId) { WebView(AndroidHost.application) }
        view.webViewClient = recorder
        return view to recorder
    }

    private fun eventually(
        what: String,
        found: () -> String = { "" },
        check: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!check()) {
            if (System.nanoTime() > deadline) fail("not within ${WAIT_SECONDS}s: $what ${found()}")
            Thread.sleep(5)
        }
    }

    private fun Job.awaitEnd() = runBlocking { withTimeout(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) { join() } }

    private fun FakeCdp.navigated(): List<String> =
        sent("Page.navigate").map {
            it.params
                .getValue("url")
                .jsonPrimitive.content
        }

    private fun assertLetGo(fake: FakeCdp) {
        eventually("the old browser is disconnected", fake::describeConnections) { fake.openConnections == 0 }
        assertTrue(fake.targets.isEmpty(), "tabs left open: ${fake.targets}")
    }

    @Test
    fun `off to on, address to address and on to off`() {
        val a = fake()
        val b = fake()
        val (holder, _) = holder(null)
        assertFalse(holder.configured)
        assertNull(holder.changedAt)
        assertFailsWith<UnsupportedOperationException> { view() }
        assertFalse("mihon_webview_up" in metrics.scrape())

        holder.apply(a.url)
        val (onA, seenA) = view()
        onA.loadUrl("http://site.example/1")
        assertEquals("finished http://site.example/1", seenA.next())
        assertContains(metrics.scrape(), "mihon_webview_pages_open 1.0")

        val done = holder.apply(b.url)
        assertContains(seenA.next(), "changed or turned off")
        assertEquals("finished http://site.example/1", seenA.next())
        done.awaitEnd()
        assertLetGo(a)
        assertContains(metrics.scrape(), "mihon_webview_pages_open 0.0")
        val (onB, seenB) = view()
        onB.loadUrl("http://site.example/2")
        assertEquals("finished http://site.example/2", seenB.next())
        // An older view goes on with the browser in use, as it does after an outage.
        onA.loadUrl("http://site.example/3")
        assertEquals("finished http://site.example/3", seenA.next())
        assertEquals(listOf("http://site.example/1"), a.navigated())
        assertEquals(listOf("http://site.example/2", "http://site.example/3"), b.navigated())
        assertContains(metrics.scrape(), "mihon_webview_up 1.0")

        holder.apply(null).awaitEnd()
        assertLetGo(b)
        assertFailsWith<UnsupportedOperationException> { view() }
        assertFalse("mihon_webview_up" in metrics.scrape())
        assertFalse("mihon_webview_pages_open" in metrics.scrape())
    }

    @Test
    fun `the same address again does nothing`() {
        val a = fake()
        val (holder, _) = holder(a.url)
        val browser = holder.current
        val (view, seen) = view()
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", seen.next())
        var told = 0
        holder.addListener { told++ }
        assertTrue(holder.apply(a.url).isCompleted)
        assertTrue(holder.apply(" ${a.url}/ ").isCompleted)
        assertSame(browser, holder.current)
        assertNull(holder.changedAt)
        assertEquals(0, told)
        // The page is still the same one, and nothing was reported to it.
        val result = LinkedBlockingQueue<String>()
        view.evaluateJavascript("1") { result += it }
        assertEquals("\"evaluated: 1\"", result.poll(WAIT_SECONDS, TimeUnit.SECONDS))
        assertTrue(seen.events.isEmpty())
        assertEquals(1, a.sent("Target.createTarget").size)
        assertEquals(1, a.connections.get())

        holder.apply(null)
        assertTrue(holder.apply(null).isCompleted)
        assertEquals(1, told)
    }

    @Test
    fun `a reset goes back to the browser from the start`() {
        val a = fake()
        val b = fake()
        val (holder, _) = holder(a.url)
        assertTrue(holder.reset().isCompleted)
        assertNull(holder.changedAt)
        holder.apply(b.url)
        holder.reset().awaitEnd()
        assertTrue(holder.current!!.address.endsWith(":${a.port}"))
        holder.apply(null)
        holder.reset()
        assertTrue(holder.current!!.address.endsWith(":${a.port}"))

        val (without, _) = holder(null)
        without.apply(a.url)
        without.reset()
        assertFalse(without.configured)
    }

    @Test
    fun `a listener that fails doesn't keep the old browser, nor the others from hearing of it`() {
        val a = fake()
        val (holder, _) = holder(a.url)
        val (view, seen) = view()
        view.loadUrl("http://site.example/held")
        eventually("the page loads") { a.navigated().isNotEmpty() }
        var told = 0
        holder.addListener { error("broken") }
        holder.addListener { told++ }
        holder.apply(null).awaitEnd()
        assertEquals(1, told)
        assertContains(seen.next(), "error http://site.example/held")
        assertLetGo(a)
    }

    @Test
    fun `a command the page had just taken is answered`() {
        val a = fake()
        val (holder, _) = holder(a.url)
        val (view, seen) = view()
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", seen.next())
        // By then the view waits for its next command.
        Thread.sleep(200)
        val results = LinkedBlockingQueue<String>()
        val release = CountDownLatch(1)
        val busy = AtomicInteger()
        // With every thread taken, the view gets the script but can't start on it before the browser goes.
        val blockers =
            List(WebViewDispatchers.CDP_THREADS) {
                CoroutineScope(WebViewDispatchers.cdp).launch {
                    busy.incrementAndGet()
                    release.await()
                }
            }
        val done =
            try {
                eventually("no thread is free") { busy.get() == WebViewDispatchers.CDP_THREADS }
                view.evaluateJavascript("1") { results += it }
                holder.apply(null)
            } finally {
                release.countDown()
            }
        assertEquals("null", results.poll(WAIT_SECONDS, TimeUnit.SECONDS), "the script wasn't answered")
        done.awaitEnd()
        blockers.forEach { it.awaitEnd() }
    }

    @Test
    fun `what is asked for after a change goes to the new browser, even while the old page is still closing`() {
        val a = fake()
        val b = fake()
        val (holder, _) = holder(a.url)
        val (view, seen) = view()
        view.loadUrl("http://site.example/held")
        eventually("the page loads") { a.navigated().isNotEmpty() }
        // The old browser hangs, so its page only goes once nobody waits for it any more.
        a.handler = { FakeCdp.Ignore }
        view.loadUrl("http://site.example/before")
        val done = holder.apply(b.url)
        view.loadUrl("http://site.example/after")
        view.evaluateJavascript("1") {}
        assertFalse(done.isCompleted)

        while (true) if (seen.next() == "finished http://site.example/after") break
        done.awaitEnd()
        assertEquals(listOf("http://site.example/after"), b.navigated())
        eventually("the script ran there too") { b.sent("Runtime.evaluate").any { it.params["expression"]?.jsonPrimitive?.content == "1" } }
    }

    @Test
    fun `nothing new starts in a browser that was replaced, though it's still connected`() {
        val a = fake()
        val (holder, _) = holder(a.url)
        val old = holder.current!!
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val work =
            CoroutineScope(Dispatchers.IO).launch {
                old.withPage {
                    started.countDown()
                    release.await()
                }
            }
        val done =
            try {
                assertTrue(started.await(WAIT_SECONDS, TimeUnit.SECONDS))
                val change = holder.apply(null)
                assertEquals(1, a.openConnections)
                assertFailsWith<BrowserChangedException> { runBlocking { old.withPage { fail("a page opened") } } }
                assertEquals(1, a.sent("Target.createTarget").size)
                change
            } finally {
                release.countDown()
            }
        work.awaitEnd()
        done.awaitEnd()
        assertLetGo(a)
    }

    @Test
    fun `an invalid address changes nothing`() {
        val a = fake()
        val (holder, _) = holder(a.url)
        val browser = holder.current
        assertFailsWith<IllegalStateException> { holder.apply("ftp://webview") }
        assertSame(browser, holder.current)
        assertNull(holder.changedAt)
        assertTrue(runBlocking { holder.check()!!.second.up })
    }

    /** What a WebView can be doing when the browser changes, and the command that shows it's there. */
    enum class Stage(
        val method: String,
        val ignored: Boolean = false,
    ) {
        CREATING_CONTEXT("Target.createBrowserContext", ignored = true),
        CREATING_PAGE("Target.createTarget", ignored = true),
        ATTACHING("Target.attachToTarget", ignored = true),
        ENABLING("Page.enable", ignored = true),
        READING_COOKIES("Storage.getCookies", ignored = true),
        NAVIGATING("Page.navigate", ignored = true),
        LOADING("Page.navigate"),
    }

    @ParameterizedTest
    @EnumSource
    fun `a load ends with an error whatever the browser was asked for, and never moves to the new one`(stage: Stage) {
        val a = fake()
        val b = fake()
        if (stage.ignored) a.handler = { if (it.method == stage.method) FakeCdp.Ignore else null }
        val (holder, provider) = holder(a.url)
        val old = holder.current!!
        val started = System.nanoTime()
        val (view, seen) = view()
        view.loadUrl("http://site.example/held")
        eventually("the load got to $stage") { a.sent(stage.method).isNotEmpty() }

        val done = holder.apply(b.url)
        assertContains(seen.next(), "http://site.example/held the browser service is unavailable: the browser service was changed")
        assertEquals("finished http://site.example/held", seen.next())
        // Noted by the time the extension hears of it, so its call can say why it failed.
        assertContains(provider.outages.since(1, started).orEmpty(), "changed or turned off")
        assertTrue(holder.changedSince(started))
        done.awaitEnd()
        eventually("the old browser is disconnected") { a.openConnections == 0 }
        assertEquals(0, old.openPages())
        assertEquals(0, old.openContexts())
        assertTrue(b.commands.isEmpty(), "the new browser was used: ${b.commands}")

        view.loadUrl("http://site.example/next")
        assertEquals("finished http://site.example/next", seen.next())
        assertEquals(listOf("http://site.example/next"), b.navigated())
        assertTrue(seen.events.isEmpty(), "reported more than once: ${seen.events}")
    }

    @Test
    fun `loads waiting for a page or their host's turn end too`() {
        val a = fake()
        val b = fake()
        val (holder, _) = holder(a.url, WebViewLimits(maxPages = 1, loadTimeout = Duration.ofMinutes(5)))
        val old = holder.current!!
        val (holding, held) = view(1)
        holding.loadUrl("http://site.example/held")
        eventually("the page is taken") { a.navigated().isNotEmpty() }
        val (forTurn, turn) = view(1)
        forTurn.loadUrl("http://site.example/turn")
        val (forPage, page) = view(2)
        forPage.addJavascriptInterface(Any(), "bridge")
        forPage.loadUrl("http://site.example/page")
        // One for each view, and another for each that asked for a page.
        eventually("both wait") { old.holds == 5 }

        holder.apply(b.url).awaitEnd()
        assertEquals(0, old.holds)
        for ((seen, name) in listOf(held to "held", turn to "turn", page to "page")) {
            assertContains(seen.next(), "error http://site.example/$name")
            assertEquals("finished http://site.example/$name", seen.next())
        }
        assertLetGo(a)
        assertEquals(0, old.openPages())
        assertEquals(listOf("http://site.example/held"), a.navigated())
        assertTrue(b.navigated().isEmpty())
        // The new browser's one page and the host's turn are free.
        forTurn.loadUrl("http://site.example/again")
        assertEquals("finished http://site.example/again", turn.next())
    }

    @Test
    fun `a script's result, and what a loaded page may still deliver, are answered`() {
        val a = fake()
        val (holder, _) = holder(a.url)
        val (view, seen) = view()
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", seen.next())
        a.handler = { if (it.method == "Runtime.evaluate") FakeCdp.Ignore else null }
        val results = LinkedBlockingQueue<String>()
        view.evaluateJavascript("slow") { results += it }
        eventually("the script runs") { a.sent("Runtime.evaluate").any { it.params["expression"]?.jsonPrimitive?.content == "slow" } }
        view.evaluateJavascript("queued") { results += it }

        holder.apply(null).awaitEnd()
        assertEquals("null", results.poll(WAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals("null", results.poll(WAIT_SECONDS, TimeUnit.SECONDS))
        // The page loaded, but the extension may be waiting for its script to call back.
        assertContains(seen.next(), "error http://site.example/")
        assertLetGo(a)
    }

    @Test
    fun `a view used after the browser was turned off fails at once and says why`() {
        val a = fake()
        val (holder, provider) = holder(a.url)
        val (view, seen) = view()
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", seen.next())
        view.stopLoading()
        eventually("the load was stopped") { a.sent("Page.stopLoading").isNotEmpty() }
        val changed = System.nanoTime()
        holder.apply(null).awaitEnd()
        // The view may note why its page ended only after the browser is let go of.
        eventually("the page's end is noted") { provider.outages.since(1, changed) != null }

        val started = System.nanoTime()
        view.loadUrl("http://site.example/off")
        assertContains(seen.next(), WebView.MESSAGE_UNSUPPORTED)
        assertEquals(WebView.MESSAGE_UNSUPPORTED, provider.missing.since(1, started))
        assertNull(provider.outages.since(1, started))
    }

    @Test
    fun `a page's cookies are saved before its browser is let go of, and go to the next one`() {
        val a = fake()
        val b = fake()
        a.handler = { command ->
            // The page sets its cookie while it loads: only the sync at the end can see it.
            if (command.method == "Storage.getCookies" && a.navigated().isNotEmpty()) {
                FakeCdp.Result(buildJsonObject { put("cookies", JsonArray(listOf(cookie("clearance", "earned")))) })
            } else {
                null
            }
        }
        val (holder, _) = holder(a.url)
        val (view, seen) = view()
        view.loadUrl("http://site.example/held")
        eventually("the page loads") { a.navigated().isNotEmpty() }
        holder.apply(b.url).awaitEnd()
        assertContains(seen.next(), "error")
        assertEquals("finished http://site.example/held", seen.next())
        assertEquals(listOf("clearance" to "earned"), jars.getValue(1).all().map { it.name to it.value })

        view.loadUrl("http://site.example/next")
        assertEquals("finished http://site.example/next", seen.next())
        val pushed =
            (
                b
                    .sent("Storage.setCookies")
                    .first()
                    .params
                    .getValue("cookies") as JsonArray
            ).single().jsonObject
        assertEquals("earned", pushed.getValue("value").jsonPrimitive.content)
    }

    private fun cookie(
        name: String,
        value: String,
    ) = buildJsonObject {
        put("name", JsonPrimitive(name))
        put("value", JsonPrimitive(value))
        put("domain", JsonPrimitive("site.example"))
        put("path", JsonPrimitive("/"))
        put("session", JsonPrimitive(true))
    }

    @Test
    fun `a browser that hangs doesn't hold up the change, nor stay connected`() {
        val a = fake()
        val b = fake()
        val (holder, _) = holder(a.url)
        val (view, seen) = view()
        view.loadUrl("http://site.example/held")
        eventually("the page loads") { a.navigated().isNotEmpty() }
        a.handler = { FakeCdp.Ignore }

        val done = holder.apply(b.url)
        // The new browser works while the old one is still being waited for.
        val (next, nextSeen) = view(2)
        next.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", nextSeen.next())
        assertFalse(done.isCompleted, "nothing was left to wait for")
        assertContains(seen.next(), "error http://site.example/held")
        done.awaitEnd()
        eventually("the old browser is disconnected") { a.openConnections == 0 }
    }

    @Test
    fun `an address nobody answers at is taken, and the way back works`() {
        val a = fake()
        val port = ServerSocket(0).use { it.localPort }
        val (holder, _) = holder(a.url)
        holder.apply("http://127.0.0.1:$port").awaitEnd()
        assertTrue(holder.configured)
        assertFalse(runBlocking { holder.check()!!.second.up })
        val (view, seen) = view()
        view.loadUrl("http://site.example/")
        assertContains(seen.next(), "can't reach the browser")
        assertEquals("finished http://site.example/", seen.next())
        holder.apply(a.url)
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", seen.next())
    }

    @Test
    fun `connecting to an address that never answers is given up`() {
        // Takes connections and says nothing.
        ServerSocket(0).use { silent ->
            val (holder, _) = holder("http://127.0.0.1:${silent.localPort}")
            val (view, seen) = view()
            view.loadUrl("http://site.example/")
            silent.accept().use {
                val changed = System.nanoTime()
                val done = holder.apply(null)
                assertContains(seen.next(), "changed or turned off")
                done.awaitEnd()
                // At once: left alone, the attempt would run until it timed out.
                val took = Duration.ofNanos(System.nanoTime() - changed)
                assertTrue(took < CdpBrowser.CONNECT_TIMEOUT.minusSeconds(2), "the attempt wasn't given up: took $took")
                assertFalse("kind=\"connect\"" in metrics.scrape(), "giving up isn't the browser's failure")
            }
        }
    }

    @Test
    fun `a check that was running reports the browser in use now`() =
        runBlocking {
            val a = fake()
            val b = fake()
            val asked = CompletableDeferred<Unit>()
            a.handler = {
                if (it.method == "Browser.getVersion") {
                    asked.complete(Unit)
                    FakeCdp.Ignore
                } else {
                    null
                }
            }
            val (holder, _) = holder(a.url)
            val check = async(Dispatchers.Default) { holder.check() }
            asked.await()
            holder.apply(b.url)
            val (browser, status) = check.await()!!
            assertSame(holder.current, browser)
            assertTrue(status.up, status.toString())
        }

    @Test
    fun `after close nothing connects any more`() {
        val a = fake()
        val (holder, _) = holder(null)
        holder.close()
        assertTrue(holder.apply(a.url).isCompleted)
        assertNull(holder.current)
    }

    @Test
    fun `changes close together end in the last one`() {
        val a = fake()
        val b = fake()
        val (holder, _) = holder(null)
        val before = holder.current
        val jobs = listOf(a.url, b.url, null, b.url, a.url, b.url).map { holder.apply(it) }
        assertNotSame(before, holder.current)
        jobs.forEach { it.awaitEnd() }
        val (view, seen) = view()
        view.loadUrl("http://site.example/")
        assertEquals("finished http://site.example/", seen.next())
        assertEquals(listOf("http://site.example/"), b.navigated())
        assertTrue(a.commands.isEmpty())
        assertTrue(holder.current!!.address.endsWith(":${b.port}"))
    }

    /**
     * WebViews of three sources load pages and run scripts while the browser changes at random
     * moments. Every load must be answered, no load may reach two browsers, one asked for
     * after a change must only reach the new browser, and nothing may be left behind.
     */
    @RepeatedTest(60)
    fun `changes at random moments`() {
        val seed = Random.nextLong()
        val random = Random(seed)
        val a = fake()
        val b = fake()
        val (holder, _) = holder(a.url)
        val used = CopyOnWriteArrayList<CdpBrowser>().apply { add(holder.current!!) }
        val ids = AtomicInteger()
        val changes = mutableListOf<Job>()
        runBlocking(Dispatchers.IO) {
            val workers =
                (1..WORKERS).map { worker ->
                    val own = Random(seed + worker)
                    launch {
                        var kept: Pair<WebView, Recorder>? = null
                        repeat(LOADS) {
                            val (view, seen) = kept ?: runCatching { view(own.nextLong(1, 4)) }.getOrNull() ?: return@repeat
                            val url =
                                "http://site${own.nextInt(2)}.example/${ids.incrementAndGet()}" + if (own.nextInt(4) == 0) "held" else ""
                            view.loadUrl(url)
                            if (url.endsWith("held")) {
                                delay(own.nextLong(5))
                                main { view.destroy() }
                                kept = null
                                return@repeat
                            }
                            answered(seen, url, "seed $seed")
                            val result = LinkedBlockingQueue<String>()
                            view.evaluateJavascript("1") { result += it }
                            result.poll(WAIT_SECONDS, TimeUnit.SECONDS) ?: fail("a script wasn't answered (seed $seed)")
                            kept = if (own.nextBoolean()) view to seen else null.also { main { view.destroy() } }
                        }
                        kept?.let { (view, _) -> main { view.destroy() } }
                    }
                }
            while (workers.any { it.isActive }) {
                val target = listOf(a, b, null).random(random)
                changes += holder.apply(target?.url)
                holder.current?.let(used::add)
                if (target != null && random.nextBoolean()) {
                    val url = "http://probe.example/${ids.incrementAndGet()}"
                    val (view, seen) = view(PROBE)
                    view.loadUrl(url)
                    assertEquals("finished $url", seen.next(), "seed $seed")
                    assertTrue(url in target.navigated(), "loaded in the wrong browser (seed $seed)")
                    main { view.destroy() }
                }
                delay(random.nextLong(8))
            }
            workers.joinAll()
        }
        changes += holder.apply(null)
        changes.forEach { it.awaitEnd() }
        listOf(a, b).forEach(::assertLetGo)
        used.forEach {
            assertEquals(0, it.holds, "seed $seed")
            assertEquals(0, it.openPages(), "seed $seed")
            assertEquals(0, it.openContexts(), "seed $seed")
        }
        val navigated = a.navigated() + b.navigated()
        assertEquals(navigated.distinct(), navigated, "a load reached the browsers twice (seed $seed)")
        eventually("no thread is left reading from a browser") {
            Thread.getAllStackTraces().keys.none { "OkHttp" in it.name && "devtools" in it.name }
        }
    }

    /** Waits until [url] finished or failed; a kept view may first hear that its last page is gone. */
    private fun answered(
        seen: Recorder,
        url: String,
        hint: String,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (seen.events.poll(1, TimeUnit.SECONDS) == "finished $url") return
        }
        fail("$url was never answered ($hint)")
    }

    private fun main(block: () -> Unit) {
        android.os.Handler(android.os.Looper.getMainLooper()).post(block)
    }

    private companion object {
        /** Well under every timeout the browser is configured with. */
        const val WAIT_SECONDS = 15L
        const val WORKERS = 6
        const val LOADS = 12
        const val PROBE = 9L
    }
}
