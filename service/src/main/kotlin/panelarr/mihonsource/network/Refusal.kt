// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import okhttp3.HttpUrl
import okhttp3.Response
import java.time.Duration
import java.time.Instant

/**
 * A site's error answer (4xx or 5xx), reduced to what may be logged: no query, cookie, request
 * header, body or user info is ever kept, and the path is masked (see [LogPath]).
 */
data class Refusal(
    val method: String,
    val status: Int,
    val host: String,
    val path: String,
    /** The response headers of [LOGGED_HEADERS] that were there, in that order. */
    val headers: List<Pair<String, String>>,
    /** The wait the site asked for with `Retry-After`, capped; null when it asked for none that is usable. */
    val retryAfterSeconds: Long?,
    /** What the networking made of the answer, such as why it wasn't solved. */
    val remark: String? = null,
) {
    companion object {
        /** No site may keep a source waiting longer than this. */
        const val MAX_RETRY_SECONDS = 3600L
        private const val FIRST_ERROR = 400
        private const val MAX_VALUE = 100
        private const val MAX_METHOD = 16
        private val LOGGED_HEADERS = listOf("Server", "Content-Type", "Retry-After", "cf-mitigated")
        private val DIGITS = Regex("[0-9]+")

        /** [response] as a refusal, or null when it isn't an error answer. */
        fun of(response: Response): Refusal? {
            if (response.code < FIRST_ERROR) return null
            val url = response.request.url
            return Refusal(
                method = printable(response.request.method, MAX_METHOD),
                status = response.code,
                host = url.host,
                path = LogPath.of(url),
                headers = LOGGED_HEADERS.mapNotNull { name -> response.header(name)?.let { name to printable(it, MAX_VALUE) } },
                retryAfterSeconds = retryAfter(response),
            )
        }

        /**
         * `Retry-After` in seconds, given as a number or an HTTP date, at most [MAX_RETRY_SECONDS].
         * A date counts from the answer's own `Date`, so a clock that is off doesn't change the wait.
         */
        private fun retryAfter(response: Response): Long? {
            val value = response.header("Retry-After")?.trim() ?: return null
            val seconds =
                if (DIGITS.matches(value)) {
                    value.toLongOrNull() ?: MAX_RETRY_SECONDS
                } else {
                    val until = response.headers.getDate("Retry-After")?.toInstant() ?: return null
                    val from = response.headers.getDate("Date")?.toInstant() ?: Instant.now()
                    Duration.between(from, until).seconds
                }
            // Zero or a time gone by asks for no wait: the caller's default is kinder to the site.
            return seconds.takeIf { it > 0 }?.coerceAtMost(MAX_RETRY_SECONDS)
        }

        private fun printable(
            value: String,
            max: Int,
        ): String = value.take(max).map { if (it.isISOControl()) ' ' else it }.joinToString("")
    }
}

/** A URL's path as it may be logged: without segments that look like secrets, and not too long. */
object LogPath {
    private const val MASK = "*"
    private const val MAX_PATH = 200

    /** Shorter segments are no token worth the name. */
    private const val TOKEN_LENGTH = 16

    /** Longer ones are masked whatever they look like. */
    private const val MAX_SEGMENT = 80

    private val SEPARATORS = charArrayOf('-', '_', '.', '~', '+', ' ', ',', ':', '(', ')', '[', ']', '!', '\'')

    /** What a URL, a query or an address inside a segment has. */
    private val SMUGGLED = charArrayOf('?', '=', '&', ';', '@', '/', '\\', '#', '%')

    /** The parts names are made of: words, numbers and the like. Random text mixes them otherwise. */
    private val PLAIN =
        Regex(
            // lowercase, UPPERCASE, a script without cases, Capitalized and camelCase.
            "\\p{Ll}{1,15}|\\p{Lu}{1,15}|\\p{Lo}{1,40}|\\p{Lu}\\p{Ll}{0,14}|\\p{Lu}?\\p{Ll}{2,12}(?:\\p{Lu}\\p{Ll}{2,12}){1,5}|" +
                "[0-9]{1,12}|[a-z]{1,12}[0-9]{1,4}|[0-9]{1,6}[a-z]{1,3}",
        )

    fun of(url: HttpUrl): String {
        val path =
            url.pathSegments
                .zip(url.encodedPathSegments)
                .joinToString("/", prefix = "/") { (decoded, encoded) -> if (isSecret(decoded)) MASK else encoded }
        // Cut after masking, so a cut never leaves the start of a token unrecognised.
        return if (path.length > MAX_PATH) path.take(MAX_PATH) + "..." else path
    }

    private fun isSecret(segment: String): Boolean =
        when {
            segment.indexOfAny(SMUGGLED) >= 0 -> true
            segment.length < TOKEN_LENGTH -> false
            segment.length > MAX_SEGMENT -> true
            else -> segment.split(*SEPARATORS).any { it.isNotEmpty() && !PLAIN.matches(it) }
        }
}
