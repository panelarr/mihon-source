// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** The work that uses one [CdpBrowser]'s pages, so that it can be ended when the browser is replaced. */
internal class BrowserLeases {
    /** Another browser, or none, took this one's place. */
    @Volatile
    var retired = false
        private set

    /** The [hold]s running now. */
    private val running: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    val count: Int get() = running.size

    /** See [CdpBrowser.hold]. */
    suspend fun <T> hold(block: suspend () -> T): T {
        val caller = currentCoroutineContext()
        try {
            return coroutineScope {
                val lease = currentCoroutineContext().job
                running += lease
                lease.invokeOnCompletion { running -= lease }
                // After it's listed: either this sees [retired], or [cancel] sees the lease.
                if (retired) throw closedError()
                block()
            }
        } catch (e: CancellationException) {
            // Cancelled itself: that comes first, whatever happened to the browser.
            caller.ensureActive()
            throw if (retired) closedError() else e
        } catch (e: WebViewUnavailableException) {
            // The connection closed under work that took too long to end.
            throw if (retired) closedError() else e
        }
    }

    /** Lets no new work start; [cancel] ends what runs. */
    fun retire() {
        retired = true
    }

    fun cancel() = running.forEach { it.cancel(CancellationException("the browser was changed")) }

    /** Waits for the work to end. False when it still runs after [timeout]. */
    suspend fun awaitEnd(timeout: Duration): Boolean = withTimeoutOrNull(timeout.toMillis()) { running.toList().joinAll() } != null

    /** Why a closed browser can't be used. */
    fun closedError(): WebViewUnavailableException =
        if (retired) BrowserChangedException() else WebViewUnavailableException("the browser connection was shut down")
}
