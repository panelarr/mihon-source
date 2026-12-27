// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.api

import com.google.protobuf.Duration
import panelarr.mihon.v1.Browser
import panelarr.mihon.v1.BrowserAddressSource
import panelarr.mihon.v1.TestBrowserResponse
import panelarr.mihon.v1.browser
import panelarr.mihon.v1.copy
import panelarr.mihon.v1.testBrowserResponse
import panelarr.mihonsource.config.WebViewLimits
import panelarr.mihonsource.webview.BrowserAddress
import panelarr.mihonsource.webview.BrowserSettings
import panelarr.mihonsource.webview.CdpBrowser
import panelarr.mihonsource.webview.test

/** The browser service as the admin API shows it: checked when read (at most every few seconds). */
internal suspend fun browserStatus(settings: BrowserSettings): Browser {
    val checked = settings.browsers.check()
    val shown = settings.shown()
    val setting =
        browser {
            shown.url?.let { url = it }
            addressSource =
                when (shown.source) {
                    BrowserSettings.Source.NONE -> BrowserAddressSource.BROWSER_ADDRESS_SOURCE_NONE
                    BrowserSettings.Source.ENVIRONMENT -> BrowserAddressSource.BROWSER_ADDRESS_SOURCE_ENVIRONMENT
                    BrowserSettings.Source.STORED -> BrowserAddressSource.BROWSER_ADDRESS_SOURCE_STORED
                }
        }
    val (browser, status) = checked ?: return setting
    return setting.copy {
        configured = true
        address = browser.address
        up = status.up
        status.browser?.let { product = it }
        status.error?.let { error = it }
        checkedAt = status.checkedAt.toTimestamp()
        pagesOpen = browser.openPages()
        maxPages = browser.maxPages
        contextsOpen = browser.openContexts()
        loadTimeout = browser.loadTimeout.toProto()
        idleTimeout = browser.idleTimeout.toProto()
    }
}

/**
 * Tries the browser at [url] and keeps nothing of it. It connects to that address only
 * (a redirect isn't followed), and says no more than whether it works, or why not.
 */
internal suspend fun runAddressTest(
    url: String,
    limits: WebViewLimits,
): TestBrowserResponse {
    val config = limits.at(BrowserAddress.require(url))
    val http =
        CdpBrowser
            .defaultClient()
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    try {
        val result = CdpBrowser(config, http).use { it.test() }
        return testBrowserResponse {
            ok = result.ok
            message = result.message
        }
    } finally {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}

/** Runs [CdpBrowser.test]; without a browser that's a failed precondition. */
internal suspend fun runBrowserTest(browser: CdpBrowser?): TestBrowserResponse {
    checkNotNull(browser) {
        "no browser service is configured: set a headless Chromium's address on the admin UI's Integrations page " +
            "(or with SetBrowser), or in MIHON_WEBVIEW_URL while none is stored there"
    }
    val result = browser.test()
    return testBrowserResponse {
        ok = result.ok
        message = result.message
        result.browser?.let { product = it }
        latency = result.latency.toProto()
    }
}

private fun java.time.Duration.toProto(): Duration =
    Duration
        .newBuilder()
        .setSeconds(seconds)
        .setNanos(nano)
        .build()
