// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Reads cookies an admin brings from a browser. Cookies are login secrets: nothing here puts
 * any part of the input into an exception or a log, and an entry that can't be read is named
 * by its position only.
 */
class CookieImport(
    /** The hosts of the source's own sites; cookies for other sites are refused. */
    private val hosts: Set<String>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class SkipReason { INVALID, EXPIRED, OTHER_SITE }

    /** [position] is the line in a `cookies.txt`, else the entry's number from 1. [name] is null when unreadable. */
    data class Skipped(
        val reason: SkipReason,
        val position: Int,
        val name: String? = null,
    )

    class Result(
        val cookies: List<Cookie>,
        val skipped: List<Skipped>,
    )

    /** One cookie as an input describes it, not yet checked. */
    private class Entry(
        val name: String,
        val value: String,
        val domain: String,
        val hostOnly: Boolean,
        val path: String = "/",
        /** Milliseconds; null for a session cookie. */
        val expiresAt: Long? = null,
        val secure: Boolean = false,
        val httpOnly: Boolean = false,
        val sameSite: String? = null,
    )

    /** A Netscape `cookies.txt`. */
    fun netscape(text: String): Result {
        val entries =
            text.removePrefix(BYTE_ORDER_MARK).lineSequence().mapIndexedNotNull { index, raw ->
                val line = raw.removeSuffix("\r")
                val httpOnly = line.startsWith(HTTP_ONLY)
                if (line.isBlank() || (line.startsWith('#') && !httpOnly)) return@mapIndexedNotNull null
                index + 1 to netscapeEntry(line.removePrefix(HTTP_ONLY), httpOnly)
            }
        return check(entries.toList())
    }

    private fun netscapeEntry(
        line: String,
        httpOnly: Boolean,
    ): Entry? {
        val fields = line.split('\t')
        if (fields.size != NETSCAPE_FIELDS) return null
        val seconds = fields[EXPIRES_FIELD].toLongOrNull()?.takeIf { it >= 0 }
        val includeSubdomains = flag(fields[SUBDOMAINS_FIELD])
        val isSecure = flag(fields[SECURE_FIELD])
        if (seconds == null || includeSubdomains == null || isSecure == null) return null
        return Entry(
            name = fields[NAME_FIELD],
            value = fields[VALUE_FIELD],
            domain = fields[DOMAIN_FIELD],
            hostOnly = !includeSubdomains,
            path = fields[PATH_FIELD],
            expiresAt = seconds.takeIf { it > 0 }?.let { millis(it.toDouble()) },
            secure = isSecure,
            httpOnly = httpOnly,
        )
    }

    /** A browser extension's JSON export: an array of cookies, or an object holding one as `cookies`. */
    fun json(text: String): Result {
        // The parser's messages quote the input, so none of them is passed on.
        val root = runCatching { Json.parseToJsonElement(text.removePrefix(BYTE_ORDER_MARK)) }.getOrNull()
        val array = root as? JsonArray ?: (root as? JsonObject)?.get("cookies") as? JsonArray
        requireNotNull(array) { "the text isn't a JSON array of cookies" }
        return check(array.mapIndexed { index, element -> index + 1 to (element as? JsonObject)?.let(::jsonEntry) })
    }

    private fun jsonEntry(cookie: JsonObject): Entry? {
        val name = cookie.text("name") ?: return null
        val value = cookie.text("value") ?: return null
        val domain = cookie.text("domain") ?: return null
        val session = cookie.primitive("session")?.booleanOrNull == true
        val written = listOf("expirationDate", "expires").firstNotNullOfOrNull { key -> cookie[key]?.takeUnless { it is JsonNull } }
        val expires = (written as? JsonPrimitive)?.doubleOrNull
        // An expiry that can't be read mustn't make a cookie that never expires.
        if (!session && written != null && !isExpiry(expires)) return null
        return Entry(
            name = name,
            value = value,
            domain = domain,
            hostOnly = cookie.primitive("hostOnly")?.booleanOrNull ?: !domain.startsWith('.'),
            path = cookie.text("path") ?: "/",
            expiresAt = expires?.takeIf { !session && it >= 0 }?.let(::millis),
            secure = cookie.primitive("secure")?.booleanOrNull == true,
            httpOnly = cookie.primitive("httpOnly")?.booleanOrNull == true,
            sameSite = sameSite(cookie.text("sameSite")),
        )
    }

    /** A time, or the -1 some exports write for a session cookie. */
    private fun isExpiry(value: Double?): Boolean = value != null && (value >= 0 || value == -1.0)

    /** A `Cookie` request header (`name=value; …`), as host-only session cookies of [url]'s host. */
    fun header(
        text: String,
        url: HttpUrl,
    ): Result {
        require(belongs(url.host)) { "the URL isn't on one of the source's sites" }
        val pairs =
            text
                .trim()
                .replaceFirst(HEADER_NAME, "")
                .split(';')
                .filter { it.isNotBlank() }
        return check(
            pairs.mapIndexed { index, pair ->
                val entry =
                    Entry(
                        name = pair.substringBefore('=').trim(),
                        value = pair.substringAfter('=').trim(),
                        domain = url.host,
                        hostOnly = true,
                        secure = url.isHttps,
                    )
                index + 1 to entry.takeIf { '=' in pair }
            },
        )
    }

    private fun check(entries: List<Pair<Int, Entry?>>): Result {
        require(entries.size <= MAX_COOKIES) { "more than $MAX_COOKIES cookies; export the source's site only" }
        val cookies = LinkedHashMap<Triple<String, String, String>, Cookie>()
        val skipped = mutableListOf<Skipped>()
        entries.forEach { (position, entry) ->
            val cookie = entry?.let(::build)
            if (cookie == null) {
                // An unreadable entry's "name" may well be its value.
                skipped += Skipped(SkipReason.INVALID, position)
            } else if (!belongs(cookie.domain)) {
                skipped += Skipped(SkipReason.OTHER_SITE, position, cookie.name)
            } else if (cookie.expiresAt <= now()) {
                skipped += Skipped(SkipReason.EXPIRED, position, cookie.name)
            } else {
                cookies[Triple(cookie.name, cookie.domain, cookie.path)] = cookie
            }
        }
        return Result(cookies.values.toList(), skipped)
    }

    /** The entry as a cookie, or null when a browser wouldn't have it or a request couldn't carry it. */
    private fun build(entry: Entry): Cookie? {
        val valid =
            entry.name.isNotEmpty() &&
                entry.name.all { it in PRINTABLE && it !in NAME_SEPARATORS } &&
                entry.value.all { it in PRINTABLE && it != ';' } &&
                entry.value == entry.value.trim() &&
                entry.name.length + entry.value.length <= MAX_COOKIE_CHARS &&
                entry.path.startsWith('/') &&
                entry.path.all { it in PRINTABLE }
        if (!valid) return null
        return runCatching {
            val domain = entry.domain.removePrefix(".")
            Cookie
                .Builder()
                .name(entry.name)
                .value(entry.value)
                .path(entry.path)
                .apply {
                    if (entry.hostOnly) hostOnlyDomain(domain) else domain(domain)
                    entry.expiresAt?.let(::expiresAt)
                    if (entry.secure) secure()
                    if (entry.httpOnly) httpOnly()
                    entry.sameSite?.let(::sameSite)
                }.build()
        }.getOrNull()
    }

    /**
     * Whether [domain] is one of the source's sites or shares its registrable domain, as a
     * sign-in or image subdomain does. Addresses and single-label hosts must match exactly.
     */
    private fun belongs(domain: String): Boolean =
        hosts.any { host ->
            val site = registrable(host)
            host == domain || (site != null && site == registrable(domain))
        }

    private fun registrable(host: String): String? = "http://$host".toHttpUrlOrNull()?.topPrivateDomain()

    private fun flag(text: String): Boolean? =
        when {
            text.equals("TRUE", ignoreCase = true) -> true
            text.equals("FALSE", ignoreCase = true) -> false
            else -> null
        }

    /** An expiry in milliseconds, from one written in seconds or, as some exports do, in milliseconds. */
    private fun millis(time: Double): Long = (if (time < LEAST_MILLIS) time * MILLIS else time).toLong()

    private fun sameSite(text: String?): String? =
        when (text?.lowercase()) {
            "strict" -> "Strict"
            "lax" -> "Lax"
            "none", "no_restriction" -> "None"
            else -> null
        }

    private fun JsonObject.primitive(key: String): JsonPrimitive? = this[key] as? JsonPrimitive

    private fun JsonObject.text(key: String): String? = primitive(key)?.takeIf { it.isString }?.content

    companion object {
        /** The most text one import takes. */
        const val MAX_BYTES = 1024 * 1024
        const val MAX_COOKIES = 3000

        /** Browsers refuse longer cookies. */
        private const val MAX_COOKIE_CHARS = 4096
        private const val NETSCAPE_FIELDS = 7
        private const val DOMAIN_FIELD = 0
        private const val SUBDOMAINS_FIELD = 1
        private const val PATH_FIELD = 2
        private const val SECURE_FIELD = 3
        private const val EXPIRES_FIELD = 4
        private const val NAME_FIELD = 5
        private const val VALUE_FIELD = 6
        private const val MILLIS = 1000

        /**
         * The first second of year 10000. A smaller expiry is in seconds, which covers every date a
         * browser can store (the last is 9999-12-31 23:59:59 UTC); a larger one is in milliseconds.
         */
        private const val LEAST_MILLIS = 253_402_300_800.0
        private const val HTTP_ONLY = "#HttpOnly_"
        private val BYTE_ORDER_MARK = Char(0xFEFF).toString()
        private const val NAME_SEPARATORS = " ;,=\""
        private val PRINTABLE = ' '..'~'
        private val HEADER_NAME = Regex("^cookie:", RegexOption.IGNORE_CASE)
    }
}
