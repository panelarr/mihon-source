// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.api.runAddressTest
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.config.WebViewLimits
import panelarr.mihonsource.fixtures.FakeCdp
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The browser's address is never followed elsewhere, even to something that would work as a browser. */
class BrowserRedirectTest {
    @TempDir
    lateinit var dir: Path

    private val elsewhere = FakeCdp()
    private val redirecting =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse
                            .Builder()
                            .code(302)
                            .addHeader("Location", "${elsewhere.url}${request.url.encodedPath}")
                            .build()
                }
            start()
        }
    private val address = "http://${redirecting.hostName}:${redirecting.port}"

    @AfterEach
    fun tearDown() {
        redirecting.close()
        elsewhere.close()
    }

    private fun assertRefused(
        ok: Boolean,
        message: String?,
    ) {
        assertFalse(ok)
        assertContains(message.orEmpty(), "redirect (HTTP 302), which isn't followed")
        assertFalse(elsewhere.url in message.orEmpty(), "the message says where the redirect leads")
        assertEquals(emptyList(), elsewhere.hostHeaders.toList())
    }

    private fun assertRefused(settings: BrowserSettings) =
        settings.use {
            val (_, status) = runBlocking { it.browsers.check() }!!
            assertRefused(status.up, status.error)
        }

    private fun BrowserSettings.use(block: (BrowserSettings) -> Unit) =
        try {
            block(this)
        } finally {
            browsers.close()
        }

    private fun settings(environment: WebViewConfig? = null) = BrowserSettings(dir.resolve("browser.json"), environment, WebViewLimits())

    @Test
    fun `a test of an address that redirects`() {
        val result = runBlocking { runAddressTest(address, WebViewLimits()) }
        assertRefused(result.ok, result.message)
    }

    @Test
    fun `a stored address that redirects`() = assertRefused(settings().also { it.set(address) })

    @Test
    fun `an environment address that redirects`() = assertRefused(settings(WebViewConfig(address)))

    @Test
    fun `a WebSocket address that redirects`() =
        assertRefused(settings(WebViewConfig("ws://${redirecting.hostName}:${redirecting.port}/devtools/browser/fake-id")))
}
