// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.slf4j.LoggerFactory
import panelarr.mihonsource.network.EffectiveProfile
import panelarr.mihonsource.network.FileCookieJar
import java.util.concurrent.ConcurrentHashMap

/** What a source's WebViews take from its network profile, looked up when a view opens a page. */
data class WebViewSourceSettings(
    /** The profile's proxy, or null for a direct connection. */
    val proxy: EffectiveProfile.Proxy?,
    /** The user agent the source's HTTP client sends to a host, used unless the extension sets its own. */
    val userAgent: (host: String) -> String,
    /** The source's cookie jar (its own, or the shared one its profile names). */
    val jar: FileCookieJar,
)

/** Finds the settings of a source's WebViews. */
fun interface WebViewSources {
    fun settings(sourceId: Long): WebViewSourceSettings
}

/**
 * Remembers what last went wrong with each source's WebViews (an unreachable browser, or a
 * refused view), so a failed call can be told apart from the site's own failure.
 */
class WebViewNotes(
    private val clock: () -> Long = System::nanoTime,
) {
    private class Note(
        val atNanos: Long,
        val message: String,
    )

    private val notes = ConcurrentHashMap<Long, Note>()

    fun record(
        sourceId: Long,
        message: String,
    ) {
        // A thread can pause between reading the clock and storing: the newer note stays.
        notes.merge(sourceId, Note(clock(), message)) { old, new -> if (new.atNanos - old.atNanos >= 0) new else old }
    }

    /** What was noted for [sourceId] at or after [sinceNanos] (`System.nanoTime`), or null. */
    fun since(
        sourceId: Long,
        sinceNanos: Long,
    ): String? = notes[sourceId]?.takeIf { it.atNanos - sinceNanos >= 0 }?.message
}

/**
 * Answers a proxy's authentication challenges (`Fetch.authRequired`) with a profile's
 * credentials, once per request: asked again means they were refused, so it gives up rather
 * than loop. Challenges from anything but the proxy are cancelled, as Android does.
 */
internal class ProxyAuth(
    private val credentials: Pair<String, String>,
) {
    private val log = LoggerFactory.getLogger(ProxyAuth::class.java)
    private val answered = ConcurrentHashMap.newKeySet<String>()

    suspend fun answer(
        page: CdpPage,
        params: JsonObject,
    ) {
        val id = params.string("requestId") ?: return
        val fromProxy = (params["authChallenge"] as? JsonObject)?.string("source") == "Proxy"
        val provide = fromProxy && answered.add(id)
        try {
            page.send(
                "Fetch.continueWithAuth",
                buildJsonObject {
                    put("requestId", JsonPrimitive(id))
                    put(
                        "authChallengeResponse",
                        buildJsonObject {
                            put("response", JsonPrimitive(if (provide) "ProvideCredentials" else "CancelAuth"))
                            if (provide) {
                                put("username", JsonPrimitive(credentials.first))
                                put("password", JsonPrimitive(credentials.second))
                            }
                        },
                    )
                },
            )
        } catch (e: WebViewException) {
            log.debug("Couldn't answer an authentication request: {}", e.message)
        }
        if (fromProxy && !provide) log.warn("The proxy refused the credentials of a source's profile")
    }
}
