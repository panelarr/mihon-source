// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import panelarr.mihonsource.config.WebViewConfig

/** A browser address that comes in over the API, or goes out over it. */
object BrowserAddress {
    private const val MAX_LENGTH = 2048

    /**
     * [address] as a browser address to store or to try, or an `IllegalArgumentException`.
     * No message quotes the address or any part of it: it may hold a secret that was never
     * meant to be there.
     */
    fun require(address: String): String {
        // Any '@': a password with a slash in it moves the '@' out of what a parser takes for user info.
        require('@' !in address) { "the browser address must not contain credentials (user:password@)" }
        require('?' !in address && '#' !in address) {
            "the browser address must not have a query or fragment, which may hold a token; " +
                "a ws(s):// address that needs one can be set in MIHON_WEBVIEW_URL"
        }
        require(address.length <= MAX_LENGTH) { "the browser address is too long" }
        return try {
            WebViewConfig.validUrl(address)
        } catch (
            @Suppress("SwallowedException") e: IllegalStateException,
        ) {
            // Its message quotes parts of the address.
            throw IllegalArgumentException("the browser address must be an http(s):// or ws(s):// URL with a valid host")
        }
    }

    /**
     * [url], a [valid][WebViewConfig.validUrl] address, as the API shows it: without user
     * info, query or fragment. Null when it can't be told where those end.
     */
    fun shown(url: String): String? {
        val scheme = url.substringBefore("://").lowercase()
        val parsed = url.replaceFirst(Regex("^ws", RegexOption.IGNORE_CASE), "http").toHttpUrlOrNull() ?: return null
        // An '@' further on means the user info didn't end where the parser thinks it did.
        if ('@' in parsed.encodedPath || '@' in parsed.encodedQuery.orEmpty() || '@' in parsed.encodedFragment.orEmpty()) return null
        val bare =
            parsed
                .newBuilder()
                .username("")
                .password("")
                .query(null)
                .fragment(null)
                .build()
                .toString()
        return "$scheme://${bare.substringAfter("://").trimEnd('/')}"
    }

    /**
     * [shown], with any path left out as `/…`: some hosted browsers carry a token there. For
     * an address nobody edits over the API, so it needn't be whole.
     */
    fun shortened(url: String): String? {
        val whole = shown(url) ?: return null
        val authority = whole.substringAfter("://")
        if ('/' !in authority) return whole
        return "${whole.substringBefore("://")}://${authority.substringBefore('/')}/…"
    }
}
