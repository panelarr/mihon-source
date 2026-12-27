// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/**
 * The documents a page's main frame has shown, by their loader, as its events tell them.
 * Events come one at a time; [shown] is a copy safe to keep.
 */
internal class MainFrameDocuments {
    var shown: Set<String> = emptySet()
        private set

    fun see(event: CdpEvent) {
        if (event.method != "Page.frameNavigated") return
        val frame = event.params["frame"] as? JsonObject ?: return
        if (frame.string("parentId") != null) return
        frame.string("loaderId")?.let { shown = shown + it }
    }
}

/**
 * One browser tab, attached as a flat session on a [CdpConnection]. Pages are opened and
 * closed by [CdpBrowser.withPage], which also enforces the page limit.
 */
class CdpPage internal constructor(
    private val connection: CdpConnection,
    val targetId: String,
    val sessionId: String,
    /** The browser context the page lives in: its cookies and storage. */
    val browserContextId: String?,
    private val loadTimeout: Duration,
    /** What the context and its source's jar last agreed on; null without a context of its own. */
    internal val contextCookies: ContextCookies? = null,
    private val loaded: (outcome: String) -> Unit = {},
) {
    /** Sends a command to this page. */
    suspend fun send(
        method: String,
        params: JsonObject = CdpConnection.EMPTY,
        timeout: Duration = CdpConnection.DEFAULT_TIMEOUT,
    ): JsonObject = connection.send(method, params, sessionId, timeout)

    /** Sends a command to the browser itself, such as `Storage.*` for this page's context. */
    suspend fun sendToBrowser(
        method: String,
        params: JsonObject = CdpConnection.EMPTY,
        timeout: Duration = CdpConnection.DEFAULT_TIMEOUT,
    ): JsonObject = connection.send(method, params, timeout = timeout)

    /** Whether the connection the page lives on is still open. */
    val isOpen: Boolean get() = connection.isOpen

    /** Calls [listener] for this page's events until the returned handle is closed. */
    fun onEvent(listener: (CdpEvent) -> Unit): AutoCloseable = connection.onEvent { if (it.sessionId == sessionId) listener(it) }

    /**
     * Loads [url] and waits for the page's load event, at most the load timeout overall.
     * Fails with [CdpLoadException] when the browser can't load it and with
     * [CdpTimeoutException] when it takes too long (the load is stopped then), and with
     * [WebViewUnavailableException] as soon as the connection drops. False for a navigation
     * within the same document, which has no load event. A load event counts only once the
     * main frame has shown the navigation's document: before that it's the page's before.
     * [answered] is told the browser's answer to the navigation, before any waiting: the new
     * document's loader, or null within the same document.
     */
    suspend fun navigate(
        url: String,
        answered: (loaderId: String?) -> Unit = {},
    ): Boolean {
        var newDocument = false
        val loadFired = CompletableDeferred<Unit>()
        val documents = MainFrameDocuments()
        val loader = AtomicReference<String?>()
        // The documents shown by the time of the latest load event. It and the loader are each set
        // before the other is read, so whichever comes last sees both.
        val loadedDocuments = AtomicReference(emptySet<String>())
        val complete = { if (loader.get() in loadedDocuments.get()) loadFired.complete(Unit) }
        val handle =
            onEvent {
                documents.see(it)
                if (it.method == LOAD_EVENT) {
                    loadedDocuments.set(documents.shown)
                    complete()
                }
            }
        // No load event follows a dropped connection.
        val dropped = connection.closed.invokeOnCompletion { loadFired.completeExceptionally(connection.closedError()) }
        try {
            val done =
                withTimeoutOrNull(loadTimeout.toMillis()) {
                    // The send may wait longer than the load: the overall timeout above always fires first,
                    // so the load is stopped below instead of the send failing on its own.
                    val result =
                        send("Page.navigate", buildJsonObject { put("url", JsonPrimitive(url)) }, loadTimeout.plus(STOP_TIMEOUT))
                    val loaderId = result.string("loaderId")
                    result.string("errorText")?.let { throw CdpLoadException("the page didn't load: $it") }
                    answered(loaderId)
                    // Without a loader the navigation stayed in the same document: no load event follows.
                    if (loaderId != null) {
                        newDocument = true
                        loader.set(loaderId)
                        complete()
                        loadFired.await()
                    }
                }
            if (done == null) {
                runCatching { send("Page.stopLoading", timeout = STOP_TIMEOUT) }
                throw CdpTimeoutException("the page took longer than ${loadTimeout.toSeconds()}s to load")
            }
            loaded("ok")
            return newDocument
        } catch (e: CdpTimeoutException) {
            loaded("timeout")
            throw e
        } catch (e: WebViewException) {
            loaded("error")
            throw e
        } finally {
            handle.close()
            dropped.dispose()
        }
    }

    /**
     * Runs [expression] in the page and returns its value as JSON (awaiting a promise),
     * or null for `undefined`. Fails with [CdpProtocolException] when the script throws.
     */
    suspend fun evaluate(expression: String): JsonElement? {
        val result =
            send(
                "Runtime.evaluate",
                buildJsonObject {
                    put("expression", JsonPrimitive(expression))
                    put("returnByValue", JsonPrimitive(true))
                    put("awaitPromise", JsonPrimitive(true))
                },
                loadTimeout,
            )
        (result["exceptionDetails"] as? JsonObject)?.let { details ->
            val description = (details["exception"] as? JsonObject)?.string("description") ?: details.string("text")
            throw CdpProtocolException("the script failed: ${description?.lineSequence()?.firstOrNull() ?: "error"}")
        }
        return (result["result"] as? JsonObject)?.get("value")
    }

    internal suspend fun close() {
        if (!connection.isOpen) return
        runCatching {
            connection.send("Target.closeTarget", buildJsonObject { put("targetId", JsonPrimitive(targetId)) }, timeout = STOP_TIMEOUT)
        }
    }

    private companion object {
        const val LOAD_EVENT = "Page.loadEventFired"
        val STOP_TIMEOUT: Duration = Duration.ofSeconds(5)
    }
}
