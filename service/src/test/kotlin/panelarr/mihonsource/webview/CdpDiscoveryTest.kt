// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import panelarr.mihonsource.config.WebViewLimits
import panelarr.mihonsource.fixtures.TrickleServer
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/** Whatever answers at a browser's address, reading `/json/version` there ends. */
class CdpDiscoveryTest {
    private fun refusal(url: String): String =
        runBlocking {
            CdpBrowser(WebViewLimits().at(url)).use { browser ->
                // Longer than the call's own limit, so that limit is what ends it.
                withTimeout(30_000) { assertFailsWith<WebViewUnavailableException> { browser.connection() } }.message!!
            }
        }

    @Test
    fun `an answer that never ends is given up on`() {
        TrickleServer().use { assertContains(refusal(it.url), "can't reach the browser") }
    }

    @Test
    fun `an answer that's too large isn't read`() {
        MockWebServer().use { server ->
            val padding = "x".repeat(128 * 1024)
            server.enqueue(
                MockResponse
                    .Builder()
                    .body("""{"webSocketDebuggerUrl":"ws://127.0.0.1:1/devtools/browser/a","padding":"$padding"}""")
                    .build(),
            )
            server.start()
            assertContains(refusal("http://localhost:${server.port}"), "too large")
        }
    }
}
