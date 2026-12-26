// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.api

import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import panelarr.mihon.v1.ClearSourceCookiesRequest
import panelarr.mihon.v1.ClearSourceCookiesResponse
import panelarr.mihon.v1.CookieFormat
import panelarr.mihon.v1.CookieSkipReason
import panelarr.mihon.v1.ImportSourceCookiesRequest
import panelarr.mihon.v1.ImportSourceCookiesResponse
import panelarr.mihon.v1.ListSourceCookiesRequest
import panelarr.mihon.v1.ListSourceCookiesResponse
import panelarr.mihon.v1.clearSourceCookiesResponse
import panelarr.mihon.v1.cookie
import panelarr.mihon.v1.importSourceCookiesResponse
import panelarr.mihon.v1.listSourceCookiesResponse
import panelarr.mihon.v1.skippedCookie
import panelarr.mihon.v1.skippedCookieCount
import panelarr.mihonsource.mihon.MihonSource
import panelarr.mihonsource.mihon.MihonSources
import panelarr.mihonsource.mihon.ResultCache
import panelarr.mihonsource.network.CookieImport
import panelarr.mihonsource.network.SourceNetworks

/** The cookie calls of `MihonIntegrationsService`. Cookie values never leave through them. */
class SourceCookiesApi(
    private val sources: MihonSources,
    private val networks: SourceNetworks,
    private val cache: ResultCache,
) {
    fun list(request: ListSourceCookiesRequest): ListSourceCookiesResponse {
        val source = sources.get(request.sourceId)
        val (jar, shared) = jarOf(source.id)
        return listSourceCookiesResponse {
            cookies +=
                jar
                    .all()
                    .sortedWith(compareBy<Cookie>({ it.domain }, { it.name }, { it.path }))
                    .map(::describe)
            shared?.let { sharedCookieJar = it }
        }
    }

    fun import(request: ImportSourceCookiesRequest): ImportSourceCookiesResponse {
        val source = sources.get(request.sourceId)
        require(request.text.toByteArray().size <= CookieImport.MAX_BYTES) {
            "the text is larger than ${CookieImport.MAX_BYTES} bytes; export the source's site only"
        }
        val sites = sitesOf(source)
        check(sites.isNotEmpty()) { "this source has no web site, so it takes no cookies" }
        val parser = CookieImport(sites.map { it.host }.toSet())
        val result = parse(parser, request, sites.first())
        val (jar, shared) = jarOf(source.id)
        if (result.cookies.isNotEmpty()) {
            // Memory changes even when the file can't be written, so the results go either way.
            try {
                jar.replace(result.cookies)
            } finally {
                dropResults(source.id, shared)
            }
        }
        return importSourceCookiesResponse {
            imported = result.cookies.size
            result.skipped
                .groupingBy { it.reason }
                .eachCount()
                .toSortedMap()
                .forEach { (why, number) ->
                    skippedCounts +=
                        skippedCookieCount {
                            reason = why.toProto()
                            count = number
                        }
                }
            skipped +=
                result.skipped.take(MAX_SKIPPED_LISTED).map { entry ->
                    skippedCookie {
                        reason = entry.reason.toProto()
                        position = entry.position
                        entry.name?.let { name = it }
                    }
                }
            shared?.let { sharedCookieJar = it }
        }
    }

    private fun parse(
        parser: CookieImport,
        request: ImportSourceCookiesRequest,
        home: HttpUrl,
    ): CookieImport.Result =
        when (request.format) {
            CookieFormat.COOKIE_FORMAT_NETSCAPE -> {
                parser.netscape(request.text)
            }

            CookieFormat.COOKIE_FORMAT_JSON -> {
                parser.json(request.text)
            }

            CookieFormat.COOKIE_FORMAT_HEADER -> {
                // The URL isn't echoed: its query may hold a token.
                val url =
                    if (request.url.isBlank()) {
                        home
                    } else {
                        requireNotNull(request.url.trim().toHttpUrlOrNull()) { "url must be an http(s) URL" }
                    }
                parser.header(request.text, url)
            }

            else -> {
                throw IllegalArgumentException("format is required")
            }
        }

    fun clear(request: ClearSourceCookiesRequest): ClearSourceCookiesResponse {
        val source = sources.get(request.sourceId)
        val domain = request.domain.takeIf { it.isNotEmpty() }?.let(::canonicalDomain)
        val (jar, shared) = jarOf(source.id)
        val erased =
            try {
                jar.erase(domain)
            } finally {
                dropResults(source.id, shared)
            }
        return clearSourceCookiesResponse {
            removed = erased
            shared?.let { sharedCookieJar = it }
        }
    }

    /** The source's jar as its profile says now, and the shared jar's name when it is one. */
    private fun jarOf(sourceId: Long) = networks.forSource(sourceId).let { network -> network.jar() to network.profile().sharedCookieJar }

    /** Cached results may have been made with the old cookies, for every source using the jar. */
    private fun dropResults(
        sourceId: Long,
        shared: String?,
    ) {
        cache.invalidate(sourceId)
        if (shared == null) return
        val jar = networks.forSource(sourceId).jar()
        sources.all().filter { networks.forSource(it.id).jar() === jar }.forEach { cache.invalidate(it.id) }
    }

    /** The source's own sites, its home page first. */
    private fun sitesOf(source: MihonSource) =
        (source.source as? HttpSource)
            ?.let { http -> listOfNotNull(source.homeUrl, runCatching { http.baseUrl }.getOrNull()) }
            .orEmpty()
            .mapNotNull { it.toHttpUrlOrNull() }

    private fun canonicalDomain(domain: String): String {
        val host = domain.trim().removePrefix(".")
        val parsed = "http://$host/".toHttpUrlOrNull()
        // Anything more than a host (a path, a port, credentials) would be a different URL.
        require(parsed != null && host.none { it in "/?#@\\" } && (':' !in host || ':' in parsed.host)) { "invalid domain" }
        return parsed.host
    }

    private fun describe(stored: Cookie) =
        cookie {
            name = stored.name
            domain = stored.domain
            path = stored.path
            if (stored.persistent) {
                expiresAt =
                    java.time.Instant
                        .ofEpochMilli(stored.expiresAt)
                        .toTimestamp()
            }
            secure = stored.secure
            httpOnly = stored.httpOnly
            hostOnly = stored.hostOnly
            stored.sameSite?.let { sameSite = it }
        }

    private fun CookieImport.SkipReason.toProto(): CookieSkipReason =
        when (this) {
            CookieImport.SkipReason.INVALID -> CookieSkipReason.COOKIE_SKIP_REASON_INVALID
            CookieImport.SkipReason.EXPIRED -> CookieSkipReason.COOKIE_SKIP_REASON_EXPIRED
            CookieImport.SkipReason.OTHER_SITE -> CookieSkipReason.COOKIE_SKIP_REASON_OTHER_SITE
        }

    private companion object {
        const val MAX_SKIPPED_LISTED = 100
    }
}
