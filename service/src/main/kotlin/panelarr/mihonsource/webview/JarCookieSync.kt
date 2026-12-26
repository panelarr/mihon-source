// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.slf4j.LoggerFactory
import panelarr.mihonsource.network.FileCookieJar
import java.io.IOException

/**
 * What a browser context and its source's jar last agreed on. Comparing each side with it
 * tells which side changed a cookie since, so an old copy never replaces a newer one. Kept
 * with the context ([CdpPage.contextCookies]) and shared by all its pages.
 */
internal class ContextCookies {
    val lock = Mutex()

    /** The context's cookies as last taken over by, or received from, the jar. */
    var seen: Map<BrowserCookie.Key, BrowserCookie> = emptyMap()

    /** The jar's cookies the context holds, as they were in the jar then. */
    var synced: Map<JarKey, Cookie> = emptyMap()
}

/** What makes a cookie one of a kind in a jar. */
internal data class JarKey(
    val name: String,
    val domain: String,
    val path: String,
) {
    constructor(cookie: Cookie) : this(cookie.name, cookie.domain, cookie.path)
}

/** A cookie as CDP reports it. */
internal class BrowserCookie(
    val raw: JsonObject,
) {
    /** What makes a cookie one of a kind in the browser, which keeps more variants apart than a jar does. */
    data class Key(
        val name: String?,
        /** With a leading dot for a domain cookie, without one for a host-only cookie. */
        val domain: String?,
        val path: String?,
        val partition: JsonElement?,
    )

    val key = Key(raw.string("name"), raw.string("domain"), raw.string("path"), raw["partitionKey"])

    /** As the jar keeps it, or null when it can't be one; the sync then leaves it alone. */
    val cookie: Cookie? = JarCookieSync.fromCdp(raw)
    val jarKey: JarKey? = cookie?.let(::JarKey)

    fun sameAs(other: BrowserCookie?): Boolean = other != null && FIELDS.all { raw[it] == other.raw[it] }

    private companion object {
        /** The fields a site or script can change; the rest is the key, or the browser's bookkeeping. */
        val FIELDS = listOf("value", "expires", "session", "secure", "httpOnly", "sameSite")
    }
}

/**
 * Keeps a source's cookie jar and its browser context in step. Before a load ([push]) the
 * context is made to match the whole jar, so redirects to the source's other hosts carry
 * their cookies too, and a cookie the extension removed is gone. After it ([pull]) only what
 * the browser changed since the last sync reaches the jar: a cookie the source's HTTP client
 * renewed meanwhile stays. Values are never logged.
 */
internal class JarCookieSync(
    val jar: FileCookieJar,
) {
    /**
     * The jar's clears and imports the context starts from. After a later one, what this context
     * holds for those domains never returns to the jar; views move on to a new context.
     */
    val generation: Long = jar.generation

    private val log = LoggerFactory.getLogger(JarCookieSync::class.java)

    /** Makes [page]'s context match the jar. [url] is the page about to load. */
    suspend fun push(
        page: CdpPage,
        url: String,
    ) = locked(page) { state, contextId ->
        take(state, read(page, contextId))
        val held = state.seen
        val wanted = jar.all().associateBy(::JarKey)
        val inBrowser = held.values.groupBy { it.jarKey }
        val outdated = wanted.filter { (key, cookie) -> state.synced[key] != cookie || key !in inBrowser }
        // An outdated cookie replaces the browser's own variant of it; other variants would be sent beside it.
        val replaces = outdated.mapValues { (key, cookie) -> inBrowser[key]?.lastOrNull { it.cookie?.hostOnly == cookie.hostOnly } }
        val unwanted =
            held.values.filter { it.jarKey != null && (it.jarKey !in wanted || (it.jarKey in outdated && replaces[it.jarKey] !== it)) }
        if (outdated.isEmpty() && unwanted.isEmpty()) return@locked
        unwanted.forEach { delete(page, it) }
        set(page, contextId, outdated.map { (key, cookie) -> toParam(cookie, url, replaces[key]?.key?.partition) })

        // What the browser really holds now: it may have refused a cookie, or a page changed one meanwhile.
        // Such a cookie is left out, or left as it was, so that the next sync still sees the difference.
        val after = read(page, contextId)
        val accepted = after.filterValues { it.jarKey in outdated && it.cookie?.value == outdated[it.jarKey]?.value }
        val untouched =
            held.filter { (key, cookie) ->
                key in after && key !in accepted &&
                    (cookie.jarKey !in outdated || cookie.sameAs(after[key]))
            }
        state.seen = untouched + accepted
        val acceptedKeys = accepted.values.mapNotNull { it.jarKey }.toSet()
        state.synced = state.synced.filterKeys { it in wanted && it !in outdated } + outdated.filterKeys { it in acceptedKeys }
    }

    /** Takes what [page]'s context changed into the jar. */
    suspend fun pull(page: CdpPage) = locked(page) { state, contextId -> take(state, read(page, contextId)) }

    /** [pull], where a failure only means the cookies come back with a later pull. */
    suspend fun pullQuietly(page: CdpPage) {
        if (!page.isOpen) return
        try {
            pull(page)
        } catch (e: WebViewException) {
            log.debug("Couldn't copy the page's cookies: {}", e.message)
        }
    }

    /**
     * Runs [block] alone for the page's context, and to its end even when the view is destroyed
     * meanwhile: stopped halfway, a cookie just pushed would look like one the browser changed.
     */
    private suspend fun locked(
        page: CdpPage,
        block: suspend (ContextCookies, contextId: String) -> Unit,
    ) {
        val state = page.contextCookies ?: return
        val contextId = page.browserContextId ?: return
        withContext(NonCancellable) { state.lock.withLock { block(state, contextId) } }
    }

    /** Applies to the jar what changed between the last sync and [now], the context's cookies. */
    private fun take(
        state: ContextCookies,
        now: Map<BrowserCookie.Key, BrowserCookie>,
    ) {
        val changed =
            now.values
                .filter { it.cookie != null && !it.sameAs(state.seen[it.key]) }
                // The jar can't tell partitions apart: the unpartitioned cookie wins.
                .sortedBy { it.key.partition == null }
                .mapNotNull { it.cookie }
                .associateBy(::JarKey)
        val present = now.values.mapNotNull { it.jarKey }.toSet()
        val removed = state.synced.filterKeys { it !in present }
        if (changed.isNotEmpty()) saving { jar.merge(changed.values.toList(), generation) }
        // The page removed it; a cookie the jar got since is another one, and stays.
        if (removed.isNotEmpty()) saving { jar.removeIf { removed[JarKey(it)] == it } }
        state.seen = now
        state.synced = state.synced - removed.keys + changed
    }

    /** The jar changes in memory first: when its file can't be written, the source still goes on with the cookies. */
    private fun saving(block: () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            log.warn("Couldn't save a source's cookies: {}", e.javaClass.name)
        }
    }

    private suspend fun read(
        page: CdpPage,
        contextId: String,
    ): Map<BrowserCookie.Key, BrowserCookie> =
        page
            .sendToBrowser("Storage.getCookies", buildJsonObject { put("browserContextId", JsonPrimitive(contextId)) })["cookies"]
            ?.jsonArray
            ?.mapNotNull { (it as? JsonObject)?.let(::BrowserCookie) }
            .orEmpty()
            .associateBy { it.key }

    private suspend fun set(
        page: CdpPage,
        contextId: String,
        cookies: List<JsonObject>,
    ) {
        if (cookies.isEmpty()) return
        try {
            page.sendToBrowser(
                "Storage.setCookies",
                buildJsonObject {
                    put("cookies", JsonArray(cookies))
                    put("browserContextId", JsonPrimitive(contextId))
                },
            )
        } catch (e: CdpProtocolException) {
            // One cookie the browser finds invalid refuses them all: find it, and go on without it.
            log.debug("The browser refused {} cookie(s): {}", cookies.size, e.message)
            if (cookies.size > 1) cookies.forEach { set(page, contextId, listOf(it)) }
        }
    }

    private suspend fun delete(
        page: CdpPage,
        cookie: BrowserCookie,
    ) {
        page.send(
            "Network.deleteCookies",
            buildJsonObject {
                listOf("name", "domain", "path", "partitionKey").forEach { field -> cookie.raw[field]?.let { put(field, it) } }
            },
        )
    }

    companion object {
        private const val MILLIS = 1000.0
        private val SAME_SITE = listOf("Strict", "Lax", "None")

        /**
         * A jar cookie as a CDP `CookieParam`. The URL scopes it like a response from that URL
         * would: the page's own origin when the cookie belongs to its host, so the browser sees
         * the same scheme and port, else the cookie's domain. [partition] is the partition of
         * the browser's cookie it replaces, if any.
         */
        fun toParam(
            cookie: Cookie,
            pageUrl: String,
            partition: JsonElement? = null,
        ): JsonObject {
            val page = pageUrl.toHttpUrlOrNull()
            val scheme = if (cookie.secure) "https" else "http"
            val url =
                if (page != null && cookie.matchesHost(page.host)) {
                    page
                        .newBuilder()
                        .encodedPath(cookie.path)
                        .query(null)
                        .fragment(null)
                        .build()
                        .toString()
                } else {
                    "$scheme://${cookie.domain}${cookie.path}"
                }
            val sameSite = SAME_SITE.firstOrNull { it.equals(cookie.sameSite, ignoreCase = true) }
            return buildJsonObject {
                put("name", JsonPrimitive(cookie.name))
                put("value", JsonPrimitive(cookie.value))
                put("url", JsonPrimitive(url))
                // Without a domain the browser keeps it for the URL's host only, as a host-only cookie is.
                if (!cookie.hostOnly) put("domain", JsonPrimitive(".${cookie.domain}"))
                put("path", JsonPrimitive(cookie.path))
                put("secure", JsonPrimitive(cookie.secure))
                put("httpOnly", JsonPrimitive(cookie.httpOnly))
                // The browser refuses None without Secure, as it would from a site.
                if (sameSite != null && (sameSite != "None" || cookie.secure)) put("sameSite", JsonPrimitive(sameSite))
                if (cookie.persistent) put("expires", JsonPrimitive(cookie.expiresAt / MILLIS))
                partition?.let { put("partitionKey", it) }
            }
        }

        private fun Cookie.matchesHost(host: String): Boolean =
            if (hostOnly) {
                host == domain
            } else {
                host == domain ||
                    host.endsWith(".$domain")
            }

        /** A CDP `Cookie` as the jar keeps it, or null when it can't be one (an invalid domain, say). */
        fun fromCdp(cookie: JsonObject): Cookie? {
            val name = cookie.string("name") ?: return null
            val value = cookie.string("value") ?: return null
            val rawDomain = cookie.string("domain")?.takeIf { it.isNotEmpty() } ?: return null
            // A leading dot marks a domain cookie; without one it's for the host only.
            val hostOnly = !rawDomain.startsWith(".")
            val domain = rawDomain.removePrefix(".")
            return runCatching {
                Cookie
                    .Builder()
                    .name(name)
                    .value(value)
                    .path(cookie.string("path") ?: "/")
                    .apply {
                        if (hostOnly) hostOnlyDomain(domain) else domain(domain)
                        val session = (cookie["session"] as? JsonPrimitive)?.booleanOrNull ?: true
                        val expires = (cookie["expires"] as? JsonPrimitive)?.doubleOrNull
                        if (!session && expires != null && expires > 0) expiresAt((expires * MILLIS).toLong())
                        if ((cookie["secure"] as? JsonPrimitive)?.booleanOrNull == true) secure()
                        if ((cookie["httpOnly"] as? JsonPrimitive)?.booleanOrNull == true) httpOnly()
                        cookie.string("sameSite")?.let(::sameSite)
                    }.build()
            }.getOrNull()
        }
    }
}
