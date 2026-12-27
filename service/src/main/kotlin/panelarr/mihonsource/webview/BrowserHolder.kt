// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlinx.coroutines.Job
import org.slf4j.LoggerFactory
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.config.WebViewLimits
import panelarr.mihonsource.metrics.Metrics
import panelarr.mihonsource.mihon.BrowserState
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Owns the optional browser service in use, and replaces it while the service runs ([apply]).
 *
 * It's the only place that knows which browser that is. Everyone else asks for [current] each
 * time they need it and never keeps it, so a change needs no switching anywhere else. Work
 * that uses pages holds on to the browser it started with ([CdpBrowser.hold]): when that one
 * is replaced, the work ends with [BrowserChangedException] and is never moved to the new one.
 */
class BrowserHolder(
    /** What `MIHON_WEBVIEW_*` says: the browser in use after [reset], and from the start unless [start] says otherwise. */
    private val initial: WebViewConfig?,
    private val limits: WebViewLimits = initial?.limits ?: WebViewLimits(),
    private val metrics: Metrics? = null,
    /** The browser in use from the start: a stored setting's. Null for none. It isn't a change. */
    start: WebViewConfig? = initial,
) : BrowserState,
    AutoCloseable {
    private class Change(
        val nanos: Long,
        val at: Instant,
    )

    private val log = LoggerFactory.getLogger(BrowserHolder::class.java)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** Browsers replaced but not let go of yet. */
    private val retiring: MutableSet<CdpBrowser> = ConcurrentHashMap.newKeySet()

    // Both change only under the lock on `this`.
    private var config: WebViewConfig? = start
    private var closed = false

    /** The browser to use now, or null for none. Ask again each time. */
    @Volatile
    var current: CdpBrowser? = start?.let(::open)
        private set

    @Volatile
    private var change: Change? = null

    override val configured: Boolean get() = current != null

    override val changedAt: Instant? get() = change?.at

    override fun changedSince(nanos: Long): Boolean = change?.let { it.nanos - nanos >= 0 } ?: false

    /**
     * Uses the browser at [url] from now on, or none when it's null. [url] is what
     * `MIHON_WEBVIEW_URL` takes; anything else throws an `IllegalStateException` and changes
     * nothing. The address in use already changes nothing either.
     *
     * It returns at once and doesn't connect, so an address nobody answers at is accepted and
     * leaves the service degraded, as at start. When it returns, no page opens in the
     * browser before it any more, and calls that had pages there are ending. The job ends once
     * that browser is let go of altogether; nobody has to wait for it.
     *
     * Calls take effect in the order they're made, so whoever stores the address too must keep
     * storing and applying together, under one lock.
     */
    fun apply(url: String?): Job = use(url?.let(limits::at))

    /** Goes back to the environment's browser, or to none if it names none. Otherwise like [apply]. */
    fun reset(): Job = use(initial)

    private fun use(wanted: WebViewConfig?): Job {
        synchronized(this) {
            if (closed || wanted == config) return DONE
            val previous = current
            val next = wanted?.let(::open)
            config = wanted
            current = next
            // After the switch: whoever started before this may have seen the old browser.
            change = Change(System.nanoTime(), Instant.now())
            log.info("The browser service for WebView sources is now {}", next?.address ?: "off")
            listeners.forEach(::tell)
            // Last, so that the calls it ends find the new state.
            return previous?.let(::letGo) ?: DONE
        }
    }

    /** One that fails mustn't keep the others from hearing of the change, or the old browser from being let go of. */
    private fun tell(listener: () -> Unit) {
        try {
            listener()
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            log.error("Couldn't act on the change of browser", e)
        }
    }

    private fun open(config: WebViewConfig) = CdpBrowser(config, metrics = metrics)

    private fun letGo(browser: CdpBrowser): Job {
        retiring += browser
        return browser.retire().also { job -> job.invokeOnCompletion { retiring -= browser } }
    }

    /** Calls [listener] after every change, before calls that used the browser before it end. */
    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    /** The browser in use and its [CdpBrowser.check], or null for none. Never the result of one replaced meanwhile. */
    suspend fun check(): Pair<CdpBrowser, CdpBrowser.Status>? {
        while (true) {
            val browser = current ?: return null
            val status = browser.check()
            if (browser === current) return browser to status
        }
    }

    /** Disconnects from every browser at once. [apply] does nothing any more. */
    override fun close() {
        synchronized(this) { closed = true }
        current?.close()
        retiring.forEach { it.close() }
    }

    private companion object {
        val DONE: Job = Job().apply { complete() }
    }
}
