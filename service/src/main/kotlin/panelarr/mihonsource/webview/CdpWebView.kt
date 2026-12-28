// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import android.os.Handler
import android.os.Looper
import android.webkit.ValueCallback
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.slf4j.LoggerFactory
import panelarr.mihonsource.compat.SourceCaller
import panelarr.mihonsource.compat.WebViewEngine
import panelarr.mihonsource.compat.WebViewProvider
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Backs every `android.webkit.WebView` with a page in the optional browser. A WebView made
 * while working for a source ([SourceCaller]) uses that source's browser context, proxy, user
 * agent and cookie jar ([sources]). One whose source can't be told loads nothing: it might
 * otherwise miss the source's proxy. Only without [sources] do views get contexts of their own.
 */
class CdpWebViewProvider(
    /** The browser to use now, or null for none; asked each time one is needed ([BrowserHolder.current]). */
    private val browsers: () -> CdpBrowser?,
    private val loadTimeout: Duration,
    private val sources: WebViewSources? = null,
    /** When each source's WebViews last found the browser unreachable. */
    val outages: WebViewNotes = WebViewNotes(),
    /** When each source's WebViews were last refused because their source couldn't be told. */
    val refusals: WebViewNotes = WebViewNotes(),
    /** When each source's WebViews last found no browser configured. */
    val missing: WebViewNotes = WebViewNotes(),
    /** Told once for each view refused because its source can't be told, on its first load. */
    private val onSourceUnknown: () -> Unit = {},
    /** The sources the calling code may be working for, when it can't be told which. */
    private val candidates: () -> List<Long> = { emptyList() },
) : WebViewProvider {
    private val ids = AtomicLong()

    override fun create(view: WebView): WebViewEngine? {
        if (browsers() == null) return null
        val source = sources?.let { found -> SourceCaller.identify()?.let { CdpWebView.Owner(it, found) } }
        return CdpWebView(
            view,
            browsers,
            "webview-${ids.incrementAndGet()}",
            loadTimeout,
            source = source,
            unidentified = sources != null && source == null,
            // Asked here: this is the extension's thread, whose stack names the extension.
            mayBelongTo = if (sources != null && source == null) candidates() else emptyList(),
            outages = outages,
            refusals = refusals,
            missing = missing,
            onSourceUnknown = onSourceUnknown,
        )
    }
}

/**
 * One WebView, driving one page of the browser over CDP.
 *
 * **Threading.** Extensions use a WebView the Android way: they create and call it on the
 * main looper (`Handler(Looper.getMainLooper())`, `Dispatchers.Main`) and block their own
 * thread, the one the source call runs on, until a callback tells them the result. That
 * thread is one of the service's I/O threads, never an RPC thread. So:
 * - every WebView method only queues a command and returns, from whatever thread it's called
 *   on: the main looper never waits for the browser;
 * - commands run in order on this view's own coroutine, which talks CDP. It runs on
 *   [WebViewDispatchers.cdp], never on the I/O threads blocked source calls hold, so the
 *   callbacks they wait for can't starve;
 * - page callbacks, URL-loading decisions and `evaluateJavascript` results are posted to the
 *   main looper; `shouldInterceptRequest` and JavaScript interface methods run on
 *   [WebViewDispatchers.blocking], as Android runs them on background threads.
 *
 * Anything extension code throws in a callback is logged (by class only) and answered as
 * Android would: a throwing `shouldInterceptRequest` lets the request through, a broken
 * response stream fails that request. Nothing it throws ends the view.
 *
 * **Contexts.** A view made for a source opens its pages in that source's browser context,
 * which all its views share and which the browser closes when idle: created with the profile's
 * proxy, given the source's user agent unless the extension sets its own, and kept in step with
 * the source's cookie jar ([JarCookieSync]: before each load, and after loads and scripts).
 * Loads of one host in one context take turns ([HostGates]), and a load waits for its turn
 * without a page, so waiting loads can't use up the pages other sources need. A load also gets
 * a new page when the source's proxy or jar changed since the page opened. A view whose source
 * can't be told ([unidentified]) loads nothing. A view with neither gets a context of its own,
 * closed with its page, whose cookies go through `CookieManager`'s shared store.
 *
 * The page opens on the first command and closes on [destroy]. A view left idle for
 * [idleLimit] gives its page back; the next command opens a fresh one.
 *
 * **A change of browser.** Each command belongs to the browser that was in use when the
 * extension asked for it ([queue] decides that, nothing else does). Only a page of that browser
 * serves it, and it never fails for what happened to another one. The page holds on to its browser
 * ([CdpBrowser.hold]) until it closes. When the browser is replaced or turned off meanwhile,
 * everything asked of it fails at once, the load the page shows included, as whatever the
 * extension still waits for from it never comes. What the extension asks next goes to the new
 * browser, or fails when there is none.
 */
internal class CdpWebView(
    private val view: WebView,
    private val browsers: () -> CdpBrowser?,
    private val contextKey: String,
    private val loadTimeout: Duration,
    private val idleLimit: Duration = loadTimeout,
    /** Runs work on the main looper, later. */
    private val main: (Runnable) -> Unit = Handler(Looper.getMainLooper())::post,
    /** The source the view works for, or null for none. */
    private val source: Owner? = null,
    /** Whether the view belongs to some source, but nobody can tell which. */
    private val unidentified: Boolean = false,
    private val outages: WebViewNotes? = null,
    /** The sources an [unidentified] view may work for: its refusal is noted for each. */
    private val mayBelongTo: List<Long> = emptyList(),
    private val refusals: WebViewNotes? = null,
    private val missing: WebViewNotes? = null,
    private val onSourceUnknown: () -> Unit = {},
) : WebViewEngine {
    /** The source a view works for, and where its settings come from. */
    class Owner(
        val sourceId: Long,
        val sources: WebViewSources,
    )

    /** Where a session's page lives and what it takes from the source, fixed when the page opens. */
    private class Binding(
        val contextKey: String,
        val proxyServer: String? = null,
        val proxyCredentials: Pair<String, String>? = null,
        val cookies: JarCookieSync? = null,
        val userAgent: ((host: String) -> String)? = null,
    ) {
        /** A context for one view only, closed with its page. */
        val ownContext: Boolean get() = cookies == null

        /** Whether a page opened for this binding still serves [other]: same proxy, credentials and jar. */
        fun sameAs(other: Binding): Boolean =
            contextKey == other.contextKey && proxyCredentials == other.proxyCredentials && cookies?.jar === other.cookies?.jar

        /** The turn a load of [url] needs: one for each host of a source's context. Null when it needs none. */
        fun turnKey(url: String?): String? {
            val host = url?.takeIf(::isHttp)?.toHttpUrlOrNull()?.host
            return if (host == null || ownContext) null else "$contextKey $host"
        }
    }

    private sealed interface Command

    private data class Load(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        /** Served as the main document instead of fetching [url] (loadDataWithBaseURL). */
        val document: Document? = null,
    ) : Command

    private data class Document(
        val data: String,
        val mimeType: String,
    )

    private data class Evaluate(
        val script: String,
        val callback: ValueCallback<String>?,
    ) : Command

    private data class AddInterface(
        val name: String,
    ) : Command

    private data class RemoveInterface(
        val name: String,
        val bridge: JsBridge,
    ) : Command

    private data object Stop : Command

    /** A command, and the browser in use when the extension asked for it (null for none): the one it belongs to. */
    private class Asked(
        val command: Command,
        val browser: CdpBrowser?,
    )

    /** A [Load] whose navigation the browser was sent: what the load events after it are weighed against. */
    private class Sent(
        val load: Load,
    ) {
        /** What the main frame showed since. Only the thread that delivers events writes it. */
        val documents = MainFrameDocuments()

        /** What became of the navigation; completed however it ends. */
        val answer = CompletableDeferred<Answer>()
    }

    /**
     * [loaderId] is the new document's, or null within the same document or when it [failed] without one.
     * [aborted] is a failed one that opened no page, so the page before is still the page.
     */
    private data class Answer(
        val loaderId: String?,
        val failed: Boolean = false,
        val aborted: Boolean = false,
    )

    /** A page event, with the navigation sent last before it and what the main frame had shown since. */
    private class Heard(
        val event: CdpEvent,
        private val sent: Sent?,
        private val shown: Set<String>,
    ) {
        /**
         * Runs [block] for a load event, with the load it answers, unless it's the page's before: after a
         * navigation to a new document, one counts only once the main frame has shown that document.
         * After an aborted navigation the page before goes on loading, and its event counts. When the
         * navigation otherwise came to nothing, whatever the page showed since is its own doing.
         */
        suspend fun ifNotStale(block: suspend (Load?) -> Unit) {
            val sent = sent ?: return block(null)
            // The answer says which document the navigation makes; the event may be here before it.
            val answer = sent.answer.await()
            when {
                !answer.failed && (answer.loaderId == null || answer.loaderId in shown) -> block(sent.load)
                answer.aborted || (answer.failed && shown.isNotEmpty()) -> block(null)
            }
        }
    }

    /** One navigation of a [Load]: a token of its own, as a reload queues the same load again. */
    private class Navigation(
        val load: Load,
    )

    private val refusalCounted = AtomicBoolean()
    private val scope =
        CoroutineScope(
            // The source goes along to every thread, so extension code the view calls works for it too.
            SupervisorJob() + WebViewDispatchers.cdp + CoroutineName("webview-$contextKey") + SourceCaller.element(source?.sourceId),
        )

    /**
     * Commands that come before those in [commands]: one a page had just taken when it was taken
     * away from the view, a load the last page couldn't take, or one that belongs to another browser.
     */
    private val backlog = ConcurrentLinkedDeque<Asked>()
    private val commands = Channel<Asked>(Channel.UNLIMITED, onUndeliveredElement = backlog::addLast)
    private val bridges = ConcurrentHashMap<String, JsBridge>()

    @Volatile private var destroyed = false

    private val turns = LoadTurns()

    /** The last load the extension asked for, so [reload] repeats its headers and document. */
    @Volatile private var lastLoad: Load? = null

    @Volatile override var url: String? = null
        private set

    @Volatile override var originalUrl: String? = null
        private set

    @Volatile override var title: String? = null
        private set

    @Volatile override var progress: Int = 0
        private set

    init {
        scope.launch { run() }
    }

    override fun loadUrl(
        url: String,
        headers: Map<String, String>,
    ) = load(Load(url, headers))

    override fun loadDataWithBaseURL(
        baseUrl: String?,
        data: String,
        mimeType: String?,
        encoding: String?,
        historyUrl: String?,
    ) {
        val type = mimeType?.takeIf { it.isNotBlank() } ?: "text/html"
        if (baseUrl != null && isHttp(baseUrl)) {
            load(Load(baseUrl, document = Document(data, type)))
        } else {
            // No http(s) origin to borrow: a data URL, which has an opaque origin like Android's about:blank base.
            val encoded = Base64.getEncoder().encodeToString(data.toByteArray(Charsets.UTF_8))
            load(Load("data:$type;charset=utf-8;base64,$encoded"))
        }
    }

    private fun load(load: Load) {
        lastLoad = load
        queue(load)
    }

    override fun evaluateJavascript(
        script: String,
        callback: ValueCallback<String>?,
    ) = queue(Evaluate(script, callback))

    override fun addJavascriptInterface(
        target: Any,
        name: String,
    ) {
        bridges[name] = JsBridge.of(target, name)
        queue(AddInterface(name))
    }

    override fun removeJavascriptInterface(name: String) {
        bridges.remove(name)?.let { queue(RemoveInterface(name, it)) }
    }

    override fun stopLoading() = queue(Stop)

    override fun reload() {
        val last = lastLoad
        val current = url
        // The extension's own load comes back whole (headers, document); a page the site moved on to by URL.
        when {
            last != null && (current == null || current == last.url) -> queue(last)
            current != null -> queue(Load(current))
        }
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        commands.close()
        scope.cancel()
    }

    private fun queue(command: Command) {
        if (destroyed) return
        // Together, whatever thread asks: so a command of another browser than the last one's tells that this one was replaced.
        synchronized(commands) {
            // Before it's sent: once it is, the load waiting may be this one.
            if (command is Load || command is Stop) turns.replace(command)
            commands.trySend(Asked(command, browsers()))
        }
    }

    /** Opens a page for the first command and serves commands until destroyed, reopening after idle closes. */
    private suspend fun run() {
        while (true) {
            val first = backlog.pollFirst() ?: commands.receiveCatching().getOrNull() ?: return
            servePage(first)
        }
    }

    /**
     * Opens a page of the browser [asked] belongs to, and serves it and the commands after it, until
     * the page has to go. By then everything asked of it is answered, or in the [backlog] for the next page.
     */
    private suspend fun servePage(asked: Asked) {
        val first = asked.command
        val browser = asked.browser
        var turn: HostGates.Turn? = null
        var session: Session? = null
        var binding: Binding? = null
        try {
            val used = browser ?: throw NoBrowserException()
            val bound = bind()
            binding = bound
            val key = bound.turnKey((first as? Load)?.url)
            val left =
                used.hold {
                    val held = key?.let { turns.await(used.gates, it, first) ?: return@hold null }
                    turn = held
                    used.withPage(bound.contextKey, bound.proxyServer) { page ->
                        val opened = Session(page, bound, used, first)
                        session = opened
                        opened.serve(first, held)
                    }
                }
            if (left != null) backlog.addFirst(Asked(left, used))
        } catch (e: CancellationException) {
            throw e
        } catch (e: WebViewException) {
            log.warn("A WebView couldn't use the browser: {}", e.message)
            val page = session
            val unanswered =
                when {
                    page == null -> listOf(first)
                    e is BrowserChangedException -> page.unanswered
                    else -> page.lost
                }
            failAll(unanswered, browser) { reason(e) }
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            // Never let one failure end the view: its later commands would go unanswered for good.
            if (fatal(e)) throw e
            log.error("A WebView's page failed: {}", e.javaClass.name)
            failAll(session?.lost ?: listOf(first), browser) { "the WebView failed" }
        } finally {
            turn?.close()
            // A source's context outlives its views (the browser closes it when idle); a view's own doesn't.
            binding?.takeIf { it.ownContext }?.let {
                withContext(NonCancellable) { runCatching { browser?.closeContext(it.contextKey) } }
            }
        }
    }

    /** Where the next page opens, from the source's settings as they are now. */
    private fun bind(): Binding {
        if (unidentified) {
            throw WebViewSettingsException(
                "can't tell which source this WebView works for, so its proxy and cookies are unknown: it was made outside a source's " +
                    "call, or on a thread of the extension's own while the extension has several sources",
            )
        }
        val owner = source ?: return Binding(contextKey)
        val settings = owner.sources.settings(owner.sourceId)
        val proxy = settings.proxy
        val socks = proxy?.type == java.net.Proxy.Type.SOCKS
        if (socks && proxy.username != null) {
            throw WebViewSettingsException(
                "the browser can't use a SOCKS proxy that needs a username and password; use an HTTP proxy for this source's profile",
            )
        }
        val server = proxy?.let { "${if (socks) "socks5" else "http"}://${hostForUrl(it.host)}:${it.port}" }
        // A new proxy needs a new context (the browser fixes it at creation); the old one closes when idle.
        val cookies = JarCookieSync(settings.jar)
        // Cleared or imported cookies need a new context too: the old one still holds what it had.
        val key =
            "source-${owner.sourceId}" + (server?.let { "-" + digest("$it ${proxy.username.orEmpty()}") } ?: "") +
                (cookies.generation.takeIf { it > 0 }?.let { "-c$it" } ?: "")
        return Binding(
            contextKey = key,
            proxyServer = server,
            proxyCredentials = proxy?.username?.let { it to proxy.password.orEmpty() },
            cookies = cookies,
            userAgent = settings.userAgent,
        )
    }

    /** Why a command failed, for the extension; what the source's call should report is noted for it. */
    private fun reason(e: WebViewException): String =
        when (e) {
            is WebViewUnavailableException -> {
                val message = "the browser service is unavailable: ${e.message}"
                source?.let { outages?.record(it.sourceId, e.message ?: "unreachable") }
                message
            }

            // For a view made while there was a browser: it was turned off since.
            is NoBrowserException -> {
                (source?.let { listOf(it.sourceId) } ?: mayBelongTo).forEach { missing?.record(it, WebView.MESSAGE_UNSUPPORTED) }
                WebView.MESSAGE_UNSUPPORTED
            }

            is WebViewSettingsException -> {
                if (unidentified && refusalCounted.compareAndSet(false, true)) onSourceUnknown()
                mayBelongTo.forEach { refusals?.record(it, e.message.orEmpty()) }
                e.message.orEmpty()
            }

            else -> {
                "the browser couldn't serve the WebView: ${e.message}"
            }
        }

    /**
     * Fails [unanswered], then what else was asked of [browser] by now, in the order it was asked.
     * What belongs to another browser stays for the next page. All of it is taken before any of it
     * is told, so what the extension asks for once it hears of these failures is tried again.
     */
    private fun failAll(
        unanswered: List<Command>,
        browser: CdpBrowser?,
        reason: () -> String,
    ) {
        val failed = unanswered.toMutableList()
        while (true) {
            val next = backlog.pollFirst() ?: commands.tryReceive().getOrNull() ?: break
            if (next.browser !== browser) {
                backlog.addFirst(next)
                break
            }
            failed += next.command
        }
        // Noted after the last of them was asked for, and before the callbacks, which may end the source's call.
        val why = reason()
        failed.forEach { fail(it, why) }
    }

    /** Tells the extension a command couldn't run: a load reports an error, a script returns null. */
    private fun fail(
        command: Command,
        reason: String,
    ) {
        when (command) {
            is Load -> reportLoadError(command.url, WebViewClient.ERROR_CONNECT, reason)
            is Evaluate -> post { command.callback?.onReceiveValue(NULL) }
            else -> Unit
        }
    }

    /** A page and what was set up on it. Lives until the view is destroyed or idle. */
    private inner class Session(
        val page: CdpPage,
        val binding: Binding,
        private val browser: CdpBrowser,
        first: Command,
    ) {
        /** The command being carried out, which the extension still waits for however the page ends. */
        @Volatile var running: Command? = first
            private set

        /** The load asked for last, until it failed or was stopped: the extension may wait for anything its page does. */
        private val shown = AtomicReference(first as? Load)

        /** The load the page is still working on, neither answered nor replaced: it ends with the page. */
        private val loading = AtomicReference<Load?>()

        /**
         * The navigation the browser was sent last: the load a load event can answer. A late event of
         * the page before must not answer it, nor a load that is still being prepared.
         */
        @Volatile private var navigated: Sent? = null

        private val pendingNavigation = AtomicReference<Navigation?>()
        private val inFlight = AtomicInteger()
        private val scriptIds = ConcurrentHashMap<String, String>()
        private var loadJob: Job? = null
        private var fetchEnabled = false
        private var userAgent: String? = null
        private var scriptsDisabled: Boolean? = null
        private var runtimeEnabled = false

        /** What the extension still waits for when the page is taken away from it, in the order it was asked. */
        val unanswered: List<Command> get() = shown.get().let { listOfNotNull(it, running.takeIf { command -> command !== it }) }

        /** What goes unanswered when the page fails, in the order it was asked. */
        val lost: List<Command> get() = loading.get().let { listOfNotNull(it, running.takeIf { command -> command !== it }) }

        private val proxyAuth = binding.proxyCredentials?.let(::ProxyAuth)

        /** Whether the main frame shows Chromium's error page for a failed load, whose load event isn't Android's. */
        @Volatile private var showingError = false

        @Volatile private var lastActivity = System.nanoTime()

        /**
         * Serves [first], whose host's [turn] is held already if it needs one, and the commands
         * after it. Returns a load this page can't take (see [begin]), for another page.
         */
        suspend fun serve(
            first: Command,
            turn: HostGates.Turn?,
        ): Load? =
            coroutineScope {
                val events = Channel<Heard>(Channel.UNLIMITED)
                val handle = listen(this, events)
                val left: Load?
                try {
                    launch { pageEvents(events) }
                    bridges.keys.forEach { install(it) }
                    left = if (handle(this, first, turn)) serveCommands(this) else first as? Load
                } finally {
                    handle.close()
                    events.close()
                    // What the page set since the last load or script still reaches the jar.
                    withContext(NonCancellable) { binding.cookies?.pullQuietly(page) }
                }
                currentCoroutineContext()[Job]?.cancelChildren()
                left
            }

        /**
         * Routes the page's events. Paused requests and binding calls are answered at once, never
         * queued behind page events: a paused request can hold up the very CDP calls a page
         * event's handling makes (a redirect the page starts on load, say).
         */
        private fun listen(
            session: CoroutineScope,
            events: Channel<Heard>,
        ): AutoCloseable =
            page.onEvent { event ->
                when (event.method) {
                    "Fetch.requestPaused" -> {
                        touch()
                        inFlight.incrementAndGet()
                        session.launch {
                            try {
                                guarded(event.method) { intercept(event.params) }
                            } finally {
                                inFlight.decrementAndGet()
                                touch()
                            }
                        }
                    }

                    // Proxy credentials, answered at once like paused requests.
                    "Fetch.authRequired" -> {
                        touch()
                        proxyAuth?.let { auth -> session.launch { guarded(event.method) { auth.answer(page, event.params) } } }
                    }

                    // Android calls interface methods on a background thread.
                    "Runtime.bindingCalled" -> {
                        touch()
                        session.launch(WebViewDispatchers.blocking) { guarded(event.method) { bindingCalled(event.params) } }
                    }

                    "Page.frameNavigated", "Page.loadEventFired" -> {
                        val sent = navigated
                        sent?.documents?.see(event)
                        events.trySend(Heard(event, sent, sent?.documents?.shown.orEmpty()))
                    }
                }
            }

        private suspend fun pageEvents(events: Channel<Heard>) {
            for (heard in events) {
                val event = heard.event
                // The page isn't idle while it has an event to answer: reading a title may take the whole load timeout.
                inFlight.incrementAndGet()
                try {
                    guarded(event.method) {
                        if (event.method == "Page.frameNavigated") onFrameNavigated(event.params) else heard.ifNotStale { onLoaded(it) }
                    }
                } catch (e: WebViewUnavailableException) {
                    throw e
                } catch (e: WebViewException) {
                    log.debug("Couldn't handle {}: {}", event.method, e.message)
                } finally {
                    inFlight.decrementAndGet()
                    touch()
                }
            }
        }

        /**
         * Runs commands as they come, until the view is destroyed or has been idle long enough,
         * or a load needs another page: that one is returned.
         */
        @OptIn(ExperimentalCoroutinesApi::class)
        private suspend fun serveCommands(scope: CoroutineScope): Load? {
            while (true) {
                val waiting = backlog.pollFirst()
                // A select, not a timeout around receive, which returns null for a command it took too late.
                val received =
                    if (waiting != null) {
                        null
                    } else {
                        select<ChannelResult<Asked>?> {
                            commands.onReceiveCatching { it }
                            onTimeout(POLL.toMillis()) { null }
                        }
                    }
                if (waiting == null && received == null) {
                    if (idle) {
                        log.debug("Closing the page of a WebView idle for {}s", idleLimit.toSeconds())
                        // The next command opens a blank page: don't report this one's state any longer.
                        url = null
                        originalUrl = null
                        title = null
                        progress = 0
                        shown.set(null)
                        return null
                    }
                    continue
                }
                val asked = waiting ?: received?.getOrNull() ?: return null
                // Another browser's command came because this one was replaced: this page is about to be taken
                // away, once everyone heard of the change. One that's being taken away takes no command either.
                if (asked.browser !== browser || !currentCoroutineContext().isActive) {
                    backlog.addFirst(asked)
                    awaitCancellation()
                }
                val command = asked.command
                touch()
                if (!handle(scope, command)) return command as? Load
            }
        }

        private fun touch() {
            lastActivity = System.nanoTime()
        }

        private val idle: Boolean
            get() = loadJob?.isActive != true && inFlight.get() == 0 && System.nanoTime() - lastActivity > idleLimit.toNanos()

        /** Runs [command]. False for a load this page can't take. */
        private suspend fun handle(
            scope: CoroutineScope,
            command: Command,
            turn: HostGates.Turn? = null,
        ): Boolean {
            running = command
            if (command is Load) shown.set(command)
            if (command is Stop) {
                shown.set(null)
                loading.set(null)
            }
            try {
                when (command) {
                    is Load -> {
                        return begin(scope, command, turn).also { running = null }
                    }

                    is Evaluate -> {
                        evaluate(command)
                    }

                    is AddInterface -> {
                        install(command.name)
                    }

                    is RemoveInterface -> {
                        uninstall(command.name, command.bridge)
                    }

                    Stop -> {
                        loadJob?.cancel()
                        page.send("Page.stopLoading")
                    }
                }
            } catch (e: WebViewUnavailableException) {
                // The connection is gone: the session ends, and what it leaves unanswered is failed after it.
                throw e
            } catch (e: WebViewException) {
                running = null
                if (command is Load) shown.compareAndSet(command, null)
                fail(command, reason(e))
            }
            running = null
            return true
        }

        /**
         * Starts [load] in place of the one before it. False when this page can't take it: the
         * source's proxy or jar changed since the page opened, or its host's turn is another
         * page's, and waiting for that here would keep this page from everyone else.
         */
        private suspend fun begin(
            scope: CoroutineScope,
            load: Load,
            turn: HostGates.Turn?,
        ): Boolean {
            // Replaced from here on: nothing is told about it any more.
            loading.set(null)
            loadJob?.cancelAndJoin()
            // When the new settings can't be used, opening another page says why.
            if (!binding.ownContext && runCatching { bind() }.getOrNull()?.sameAs(binding) != true) return false
            val key = binding.turnKey(load.url)
            val held = turn ?: key?.let { browser.gates.tryEnter(it) ?: return false }
            loading.set(load)
            // On completion rather than in the job: a job cancelled before it starts never runs.
            loadJob = scope.launch { load(load) }.also { job -> job.invokeOnCompletion { held?.close() } }
            return true
        }

        private suspend fun load(load: Load) {
            originalUrl = load.url
            progress = 0
            var navigation: Navigation? = null
            var sent: Sent? = null
            try {
                applySettings(load.url)
                if (!fetchEnabled && needsFetch(load)) {
                    page.send(
                        "Fetch.enable",
                        buildJsonObject {
                            put("patterns", jsonArrayOf(buildJsonObject { put("urlPattern", JsonPrimitive("*")) }))
                            if (binding.proxyCredentials != null) put("handleAuthRequests", JsonPrimitive(true))
                        },
                    )
                    fetchEnabled = true
                }
                if (isHttp(load.url)) binding.cookies?.push(page, load.url) ?: WebViewCookies.push(page, load.url)
                navigation = Navigation(load)
                pendingNavigation.set(navigation)
                val next = Sent(load).also { sent = it }
                navigated = next
                // Without a new document no load event answers it.
                if (!page.navigate(load.url) { next.answer.complete(Answer(it)) }) loading.compareAndSet(load, null)
                // Before the next load of this host starts: it should find what this one earned.
                binding.cookies?.pullQuietly(page)
            } catch (e: CdpLoadException) {
                val text = e.message.orEmpty().substringAfter("load: ")
                // Aborted: no page came of it (a javascript: URL, a 204, a download, an overridden redirect), or it was
                // replaced. No error for that, as on Android.
                if ("ERR_ABORTED" !in text) {
                    failed(load, errorCode(text), text)
                } else {
                    sent?.answer?.complete(Answer(loaderId = null, failed = true, aborted = true))
                    loading.compareAndSet(load, null)
                }
            } catch (e: CdpTimeoutException) {
                failed(load, WebViewClient.ERROR_TIMEOUT, e.message.orEmpty())
            } catch (e: CdpProtocolException) {
                failed(load, WebViewClient.ERROR_UNKNOWN, e.message.orEmpty())
            } finally {
                // No effect once the browser answered.
                sent?.answer?.complete(Answer(loaderId = null, failed = true))
                // Only this load's: a load that replaced it may have set its own already.
                navigation?.let { pendingNavigation.compareAndSet(it, null) }
                touch()
            }
        }

        private fun failed(
            load: Load,
            code: Int,
            description: String,
        ) {
            loading.compareAndSet(load, null)
            // Only if it's still the one shown: a load asked for meanwhile stays.
            shown.compareAndSet(load, null)
            reportLoadError(load.url, code, description)
        }

        /** Whether [load] needs requests paused: for its headers or document, for the client, or for proxy credentials. */
        private fun needsFetch(load: Load): Boolean =
            load.headers.isNotEmpty() || load.document != null || interceptsRequests(view.webViewClient) ||
                binding.proxyCredentials != null

        /**
         * The user agent and JavaScript switch from the view's settings, sent when they changed.
         * A view whose extension left the user agent alone uses the source's, as its HTTP
         * client sends to [url]'s host: clearance cookies only work with the agent they were
         * issued for.
         */
        private suspend fun applySettings(url: String) {
            val settings = view.settings
            val own = settings.userAgentString
            val sourceAgent = binding.userAgent
            val agent =
                if (sourceAgent != null && own == WebSettings.getDefaultUserAgent(null)) {
                    sourceAgent(url.toHttpUrlOrNull()?.host.orEmpty())
                } else {
                    own
                }
            if (agent != userAgent) {
                page.send("Emulation.setUserAgentOverride", buildJsonObject { put("userAgent", JsonPrimitive(agent)) })
                userAgent = agent
            }
            val disabled = !settings.javaScriptEnabled
            if (disabled != scriptsDisabled) {
                page.send("Emulation.setScriptExecutionDisabled", buildJsonObject { put("value", JsonPrimitive(disabled)) })
                scriptsDisabled = disabled
            }
        }

        private suspend fun evaluate(command: Evaluate) {
            val result =
                try {
                    page.send(
                        "Runtime.evaluate",
                        buildJsonObject {
                            put("expression", JsonPrimitive(command.script))
                            put("returnByValue", JsonPrimitive(true))
                        },
                        loadTimeout,
                    )
                } catch (e: CdpProtocolException) {
                    // A value that can't be returned as JSON, for one: Android answers null.
                    log.debug("evaluateJavascript failed: {}", e.message)
                    null
                }
            val json = result?.let(::scriptResult) ?: NULL
            // A script may set cookies (document.cookie): they reach the jar before the extension reads it.
            binding.cookies?.pullQuietly(page)
            post { command.callback?.onReceiveValue(json) }
        }

        private suspend fun install(name: String) {
            val bridge = bridges[name] ?: return
            // Only once a binding needs it: sites can detect the Runtime domain.
            if (!runtimeEnabled) {
                page.send("Runtime.enable")
                runtimeEnabled = true
            }
            page.send("Runtime.addBinding", buildJsonObject { put("name", JsonPrimitive(bridge.binding)) })
            val added =
                page.send("Page.addScriptToEvaluateOnNewDocument", buildJsonObject { put("source", JsonPrimitive(bridge.script())) })
            added.string("identifier")?.let { scriptIds[name] = it }
        }

        private suspend fun uninstall(
            name: String,
            bridge: JsBridge,
        ) {
            scriptIds.remove(name)?.let {
                page.send("Page.removeScriptToEvaluateOnNewDocument", buildJsonObject { put("identifier", JsonPrimitive(it)) })
            }
            page.send("Runtime.removeBinding", buildJsonObject { put("name", JsonPrimitive(bridge.binding)) })
        }

        private fun onFrameNavigated(params: JsonObject) {
            val frame = params["frame"] as? JsonObject
            val navigated = frame?.string("url")
            if (navigated == null || frame.string("parentId") != null) return
            // Chromium's own error page for a failed load isn't a page load to Android; the failure was reported.
            showingError = isErrorPage(navigated) || frame.string("unreachableUrl") != null
            if (showingError) return
            url = navigated
            progress = STARTED
            post { view.webViewClient.onPageStarted(view, navigated, null) }
        }

        /** Tells the extension the page is loaded, which answers [load]. */
        private suspend fun onLoaded(load: Load?) {
            if (showingError) return
            val loaded = url?.takeUnless(::isErrorPage) ?: return
            if (binding.cookies != null) {
                binding.cookies.pullQuietly(page)
            } else if (isHttp(loaded)) {
                WebViewCookies.pull(page, loaded)
            }
            title =
                try {
                    (page.evaluate("document.title") as? JsonPrimitive)?.content
                } catch (e: WebViewUnavailableException) {
                    throw e
                } catch (e: WebViewException) {
                    // Refused or not answered in time: the page is loaded all the same.
                    log.debug("Couldn't read the page title: {}", e.message)
                    null
                }
            progress = DONE
            load?.let { loading.compareAndSet(it, null) }
            post { view.webViewClient.onPageFinished(view, loaded) }
        }

        private fun bindingCalled(params: JsonObject) {
            val name = params.string("name") ?: return
            val payload = params.string("payload") ?: return
            bridges.values.firstOrNull { it.binding == name }?.call(payload)
        }

        private suspend fun intercept(params: JsonObject) {
            val paused = PausedRequest.from(params, page.targetId) ?: return
            val ours = if (paused.mainFrame && !paused.redirect) pendingNavigation.getAndSet(null)?.load else null
            try {
                val document = ours?.document
                when {
                    document != null -> {
                        val type = "${document.mimeType}; charset=utf-8"
                        page.fulfill(paused.id, document.data.toByteArray(Charsets.UTF_8), HTTP_OK, "OK", mapOf("Content-Type" to type))
                    }

                    // A navigation the page started, or a redirect: the extension may take it over.
                    paused.mainFrame && ours == null && overridden(paused) -> {
                        page.abort(paused.id, "Aborted")
                    }

                    else -> {
                        respond(paused, ours?.headers.orEmpty())
                    }
                }
            } catch (e: WebViewException) {
                // The page or connection went away; the browser drops the request with it.
                log.debug("Couldn't answer an intercepted request: {}", e.message)
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Throwable,
            ) {
                if (fatal(e)) throw e
                // Never leave the browser waiting on it: that request fails, the page goes on.
                log.warn("Couldn't answer an intercepted request: {}", e.javaClass.name)
                page.abort(paused.id, "Failed")
            }
        }

        private suspend fun overridden(paused: PausedRequest): Boolean {
            val request = paused.toWebResourceRequest(emptyMap())
            return onMain("shouldOverrideUrlLoading", false) { view.webViewClient.shouldOverrideUrlLoading(view, request) }
        }

        /** Answers with what `shouldInterceptRequest` returns, or lets the request through with [extraHeaders]. */
        private suspend fun respond(
            paused: PausedRequest,
            extraHeaders: Map<String, String>,
        ) {
            val request = paused.toWebResourceRequest(extraHeaders)
            val response =
                withContext(WebViewDispatchers.blocking) {
                    extension("shouldInterceptRequest", null) { view.webViewClient.shouldInterceptRequest(view, request) }
                }
            if (response == null) {
                page.send(
                    "Fetch.continueRequest",
                    buildJsonObject {
                        put("requestId", JsonPrimitive(paused.id))
                        if (extraHeaders.isNotEmpty()) put("headers", headerArray(paused.headers + extraHeaders))
                    },
                )
                return
            }
            val body =
                withContext(WebViewDispatchers.blocking) {
                    extension("shouldInterceptRequest's response", null) { response.data?.use { it.readAllBytes() } ?: ByteArray(0) }
                }
            if (body == null) {
                // Android fails the request when the extension's stream breaks.
                page.abort(paused.id, "Failed")
                return
            }
            val headers = response.responseHeaders.orEmpty().toMutableMap()
            if (headers.keys.none { it.equals("Content-Type", ignoreCase = true) } && response.mimeType != null) {
                headers["Content-Type"] = response.mimeType + (response.encoding?.let { "; charset=$it" } ?: "")
            }
            page.fulfill(paused.id, body, response.statusCode, response.reasonPhrase, headers)
        }
    }

    private fun reportLoadError(
        failed: String,
        code: Int,
        description: String,
    ) {
        // Android shows the failed URL from now on, not the page before it.
        url = failed
        title = failed
        progress = DONE
        val request = WebViewRequest(failed, mainFrame = true)
        val error = WebViewError(code, description)
        post {
            view.webViewClient.onReceivedError(view, request, error)
            view.webViewClient.onPageFinished(view, failed)
        }
    }

    /** Runs [block] on the main looper as working for the view's source, unless the view is destroyed by then. */
    private fun post(block: () -> Unit) {
        main(SourceCaller.bind(source?.sourceId) { if (!destroyed) block() })
    }

    /** Runs [block] on the main looper and waits for its answer, at most the load timeout. */
    private suspend fun <T> onMain(
        what: String,
        fallback: T,
        block: () -> T,
    ): T {
        val answer = CompletableDeferred<T>()
        main(
            SourceCaller.bind(source?.sourceId) {
                try {
                    answer.complete(if (destroyed) fallback else extension(what, fallback, block))
                } finally {
                    // A fatal error rethrown by [extension] still leaves the browser an answer.
                    answer.complete(fallback)
                }
            },
        )
        return withTimeoutOrNull(loadTimeout.toMillis()) { answer.await() } ?: fallback
    }

    /**
     * Calls extension code; anything it throws (an `Error` too, as a missing class or `TODO()`
     * gives) is logged by class only and answered with [fallback]. Only a broken JVM goes on.
     */
    private fun <T> extension(
        what: String,
        fallback: T,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            if (fatal(e)) throw e
            log.warn("The extension's {} failed: {}", what, e.javaClass.name)
            fallback
        }

    companion object {
        const val NULL = "null"
        private val log = LoggerFactory.getLogger(CdpWebView::class.java)
        private const val STARTED = 10
        private const val HTTP_OK = 200
        private const val DONE = 100
        private val POLL: Duration = Duration.ofSeconds(1)

        /**
         * Runs [block], logging anything but a WebView error or cancellation (by class only: it may
         * come from extension code) instead of letting it end the session.
         */
        private suspend fun guarded(
            what: String,
            block: suspend () -> Unit,
        ) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: WebViewException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Throwable,
            ) {
                if (fatal(e)) throw e
                log.warn("Couldn't handle {}: {}", what, e.javaClass.name)
            }
        }

        fun isHttp(url: String): Boolean = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

        private fun isErrorPage(url: String): Boolean = url.startsWith("chrome-error:")

        /** A host as it goes in a URL: IPv6 addresses in brackets. */
        private fun hostForUrl(host: String): String = if (':' in host && !host.startsWith("[")) "[$host]" else host

        /** A short stable name for [text], so context keys never carry proxy addresses or user names. */
        private fun digest(text: String): String =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(text.toByteArray())
                .take(DIGEST_BYTES)
                .joinToString("") { "%02x".format(it) }

        private const val DIGEST_BYTES = 6

        /** A JVM that can't go on, as the source calls treat it; anything else a view survives. */
        private fun fatal(e: Throwable): Boolean = e is VirtualMachineError && e !is OutOfMemoryError && e !is StackOverflowError

        /** Whether [client] overrides the callbacks that need requests paused. */
        fun interceptsRequests(client: WebViewClient): Boolean {
            val type = client.javaClass
            val view = WebView::class.java
            return listOf(
                "shouldInterceptRequest" to android.webkit.WebResourceRequest::class.java,
                "shouldInterceptRequest" to String::class.java,
                "shouldOverrideUrlLoading" to android.webkit.WebResourceRequest::class.java,
                "shouldOverrideUrlLoading" to String::class.java,
            ).any { (name, arg) -> type.getMethod(name, view, arg).declaringClass != WebViewClient::class.java }
        }

        /** Android's error code for a Chromium net error such as `net::ERR_NAME_NOT_RESOLVED`. */
        fun errorCode(text: String): Int =
            when {
                "NAME_NOT_RESOLVED" in text || "NAME_RESOLUTION_FAILED" in text -> WebViewClient.ERROR_HOST_LOOKUP
                "TIMED_OUT" in text -> WebViewClient.ERROR_TIMEOUT
                "TOO_MANY_REDIRECTS" in text -> WebViewClient.ERROR_REDIRECT_LOOP
                "SSL" in text || "CERT_" in text -> WebViewClient.ERROR_FAILED_SSL_HANDSHAKE
                "UNKNOWN_URL_SCHEME" in text -> WebViewClient.ERROR_UNSUPPORTED_SCHEME
                "INVALID_URL" in text -> WebViewClient.ERROR_BAD_URL
                "CONNECTION" in text || "ADDRESS_UNREACHABLE" in text || "PROXY" in text -> WebViewClient.ERROR_CONNECT
                else -> WebViewClient.ERROR_UNKNOWN
            }

        /**
         * `Runtime.evaluate`'s answer as Android's evaluateJavascript gives it: JSON, so a
         * string comes back quoted; undefined, functions, values JSON can't hold and a
         * thrown script give "null".
         */
        fun scriptResult(result: JsonObject): String {
            if (result["exceptionDetails"] != null) return NULL
            val value = result["result"] as? JsonObject ?: return NULL
            return when (value.string("type")) {
                "undefined", "function", "symbol" -> NULL
                else -> value["value"]?.toString() ?: NULL
            }
        }
    }
}
