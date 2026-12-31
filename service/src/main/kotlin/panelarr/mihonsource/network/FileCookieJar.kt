// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import panelarr.mihonsource.storage.JsonFile
import java.nio.file.Path

/**
 * A cookie jar kept in memory and mirrored to a JSON file, so logins and clearance cookies
 * survive restarts. One jar per source (or per named shared jar).
 */
class FileCookieJar(
    file: Path,
    private val now: () -> Long = System::currentTimeMillis,
) : CookieJar {
    private val store = JsonFile(file, ListSerializer(StoredCookie.serializer()), private = true)
    private val cookies: MutableList<Cookie>

    /** The user agents the jar's clearance cookies are bound to. */
    internal val agents = ClearanceAgents(this)

    init {
        val time = now()
        val loaded =
            store
                .read()
                .orEmpty()
                .mapNotNull { stored -> stored.toCookie()?.let { it to stored.userAgents } }
                .filter { (cookie, _) -> cookie.expiresAt > time }
        cookies = loaded.map { it.first }.toMutableList()
        loaded.forEach { (cookie, bound) -> agents.read(cookie, bound) }
    }

    private var discarded = false

    /** What solvers put into this jar and may still take out again. */
    internal val trials = CookieTrials(this)

    /** The domains cleared or imported (null: the whole jar), with the [CookieClears] mark of the last time. */
    private val barriers = HashMap<String?, Long>()

    /** The mark of the last clear or import, or 0. What was copied out of the jar before it is out of date. */
    @Volatile
    var generation: Long = 0
        private set

    @Synchronized
    override fun saveFromResponse(
        url: HttpUrl,
        cookies: List<Cookie>,
    ) {
        val since = CookieClears.startedAt()
        val fresh = cookies.filterNot { outdated(it, since) }
        if (fresh.isEmpty()) return
        fresh.forEach { cookie ->
            // One that ran out takes its user agent along; renewing it keeps the agent.
            this.cookies.removeAll {
                val same = it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path
                if (same && it.expiresAt <= now()) agents.expired(it)
                same
            }
            if (cookie.expiresAt > now()) this.cookies += cookie
        }
        persist()
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val time = now()
        if (cookies.removeAll { it.expiresAt <= time }) persist()
        return cookies.filter { it.matches(url) }
    }

    /** All cookies that would be sent to [url]. */
    @Synchronized
    fun get(url: HttpUrl): List<Cookie> = cookies.filter { it.matches(url) && it.expiresAt > now() }

    /** Every cookie in the jar that hasn't expired. */
    @Synchronized
    fun all(): List<Cookie> {
        val time = now()
        return cookies.filter { it.expiresAt > time }
    }

    /**
     * Stores [incoming], replacing cookies with the same name, domain and path, and writes the
     * file only when something changed. Cookies of a domain cleared after the mark [since] are
     * left out. Returns how many cookies were new or different.
     */
    @Synchronized
    fun merge(
        incoming: List<Cookie>,
        since: Long = CookieClears.startedAt(),
    ): Int = apply(incoming, since).also { if (it > 0) persist() }

    /** [merge] in memory only. */
    private fun apply(
        incoming: List<Cookie>,
        since: Long,
    ): Int {
        val time = now()
        var changed = 0
        incoming.filterNot { outdated(it, since) }.forEach { cookie ->
            val index = cookies.indexOfFirst { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
            val existing = cookies.getOrNull(index)
            if (existing != null && existing.expiresAt <= time) agents.expired(existing)
            when {
                cookie.expiresAt <= time -> if (existing != null) cookies.removeAt(index).also { changed++ }
                existing == cookie -> Unit
                existing != null -> cookies[index] = cookie.also { changed++ }
                else -> cookies.add(cookie).also { changed++ }
            }
        }
        return changed
    }

    /** Removes the cookies [predicate] matches. True when there were any. */
    @Synchronized
    fun removeIf(predicate: (Cookie) -> Boolean): Boolean {
        val removed = cookies.removeAll(predicate)
        if (removed) persist()
        return removed
    }

    /** Removes cookies for [url]'s host, optionally only those named in [names]. Returns how many. */
    @Synchronized
    fun remove(
        url: HttpUrl,
        names: Collection<String>? = null,
    ): Int {
        val before = cookies.size
        cookies.removeAll { cookie ->
            (cookie.domain == url.host || url.host.endsWith(".${cookie.domain}")) && (names == null || cookie.name in names)
        }
        val removed = before - cookies.size
        if (removed > 0) persist()
        return removed
    }

    @Synchronized
    fun clear() {
        cookies.clear()
        persist()
    }

    /**
     * Removes every cookie, or those of [domain] and its subdomains, for good: requests and
     * WebViews that started earlier can't store that domain's cookies again. Returns how many
     * cookies that hadn't expired were removed.
     */
    @Synchronized
    fun erase(domain: String? = null): Int {
        mark(listOf(domain))
        val time = now()
        val erased = cookies.filter { domain == null || within(it.domain, domain) }
        cookies.removeAll(erased.toSet())
        persist()
        return erased.count { it.expiresAt > time }
    }

    /**
     * Stores the cookies of a login brought in from outside: work that started earlier can't
     * store cookies anywhere under their registrable domain, where it would be sent beside them.
     */
    @Synchronized
    fun replace(incoming: List<Cookie>) {
        if (incoming.isEmpty()) return
        mark(incoming.map { registrable(it.domain) })
        agents.importedOver(incoming, ::registrable)
        apply(incoming, since = generation)
        // Also when nothing differs: after a failed write, memory is ahead of the file.
        persist()
    }

    /** Addresses and single-label hosts have none, and stand for themselves. */
    private fun registrable(host: String): String = "http://$host".toHttpUrlOrNull()?.topPrivateDomain() ?: host

    private fun mark(domains: List<String?>) {
        val mark = CookieClears.next()
        domains.forEach { barriers[it] = mark }
        generation = mark
    }

    /** Whether [cookie], brought by work that started at the mark [since], has been cleared since. */
    @Synchronized
    internal fun outdated(
        cookie: Cookie,
        since: Long,
    ): Boolean = barriers.any { (domain, mark) -> mark > since && (domain == null || within(cookie.domain, domain)) }

    private fun within(
        host: String,
        domain: String,
    ): Boolean = host == domain || host.endsWith(".$domain")

    /** Empties the jar and deletes its file for good: whoever still holds the jar can't write it again. */
    @Synchronized
    fun discard() {
        discarded = true
        cookies.clear()
        agents.retain(cookies)
        store.delete()
    }

    /** Writes the file. The caller holds the jar's lock. */
    internal fun persist() {
        agents.retain(cookies)
        if (!discarded) store.write(cookies.map { StoredCookie.of(it, agents.written(it)) })
    }

    @Serializable
    private data class StoredCookie(
        val name: String,
        val value: String,
        val expiresAt: Long,
        val domain: String,
        val path: String,
        val secure: Boolean,
        val httpOnly: Boolean,
        val hostOnly: Boolean,
        val persistent: Boolean,
        val sameSite: String? = null,
        /** Absent in files of earlier versions, which ignore it in newer ones. */
        val userAgents: Map<String, String> = emptyMap(),
    ) {
        fun toCookie(): Cookie? =
            runCatching {
                Cookie
                    .Builder()
                    .name(name)
                    .value(value)
                    .path(path)
                    .apply {
                        // Setting any expiry makes a cookie persistent. Earlier versions rewrote session
                        // cookies as persistent ones expiring at the latest date there is.
                        if (persistent && this@StoredCookie.expiresAt < LATEST_DATE) expiresAt(this@StoredCookie.expiresAt)
                        if (hostOnly) hostOnlyDomain(domain) else domain(domain)
                        if (secure) secure()
                        if (httpOnly) httpOnly()
                        this@StoredCookie.sameSite?.let(::sameSite)
                    }.build()
            }.getOrNull()

        companion object {
            /** The end of year 9999: what OkHttp gives a session cookie, and the latest it takes. */
            private const val LATEST_DATE = 253_402_300_799_999L

            fun of(
                cookie: Cookie,
                userAgents: Map<String, String>,
            ) = StoredCookie(
                name = cookie.name,
                value = cookie.value,
                expiresAt = cookie.expiresAt,
                domain = cookie.domain,
                path = cookie.path,
                secure = cookie.secure,
                httpOnly = cookie.httpOnly,
                hostOnly = cookie.hostOnly,
                persistent = cookie.persistent,
                sameSite = cookie.sameSite,
                userAgents = userAgents,
            )
        }
    }
}
