// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** What the API accepts as a browser address, and what it shows of one. */
class BrowserAddressTest {
    /** The message of the refusal of [address], which quotes nothing of it. */
    private fun refusal(address: String): String {
        val message = assertFailsWith<IllegalArgumentException> { BrowserAddress.require(address) }.message!!
        listOf("alice", "hunter", "s3cret", "nowhere").forEach {
            assertFalse(it in message, "'$message' quotes a part of $address")
        }
        return message
    }

    @Test
    fun `addresses as MIHON_WEBVIEW_URL takes them are accepted`() {
        assertEquals("http://webview:9222", BrowserAddress.require(" http://webview:9222/ "))
        assertEquals("ws://my_browser:9222/devtools/browser/abc", BrowserAddress.require("ws://my_browser:9222/devtools/browser/abc"))
        assertEquals("https://[::1]:9222", BrowserAddress.require("https://[::1]:9222"))
    }

    @Test
    fun `credentials are refused first, however they're written`() {
        listOf(
            "http://alice:hunter2@nowhere:9222",
            "ws://alice@nowhere:9222",
            "http://alice:hun/ter@nowhere",
            "http://alice:hun?ter#2@nowhere",
            // Wrong in other ways too.
            "ftp://alice:hunter2@nowhere",
            "alice:hunter2@nowhere",
        ).forEach { assertEquals("the browser address must not contain credentials (user:password@)", refusal(it)) }
    }

    @Test
    fun `a query, a fragment or anything that isn't such a URL is refused`() {
        refusal("http://nowhere:9222?token=s3cret")
        refusal("ws://nowhere:9222/devtools#s3cret")
        refusal("ftp://nowhere")
        refusal("s3cret")
        refusal("s3cret://nowhere")
        refusal("http://no where:9222")
        refusal("http://nowhere:s3cret")
        refusal("http://nowhere/" + "s3cret".repeat(400))
    }

    @Test
    fun `an address is shown without user info, query or fragment`() {
        assertEquals("http://webview:9222", BrowserAddress.shown("http://webview:9222"))
        assertEquals("http://webview:9222", BrowserAddress.shown("http://alice:hunter2@webview:9222?token=s3cret#s3cret"))
        assertEquals(
            "wss://browsers.example/devtools/browser/abc",
            BrowserAddress.shown("WSS://alice@browsers.example/devtools/browser/abc?t=s3cret"),
        )
        assertEquals("ws://[::1]:9222", BrowserAddress.shown("ws://[::1]:9222/"))
    }

    @Test
    fun `an address shortened for show has no path either`() {
        assertEquals("http://webview:9222", BrowserAddress.shortened("http://webview:9222/"))
        assertEquals("wss://browsers.example/…", BrowserAddress.shortened("wss://alice@browsers.example/s3cret/devtools?t=s3cret"))
        assertEquals("ws://[::1]:9222/…", BrowserAddress.shortened("ws://[::1]:9222/devtools/browser/abc"))
        assertNull(BrowserAddress.shortened("http://alice:12/hunter@webview:9222"))
    }

    @Test
    fun `an address whose user info can't be told apart isn't shown at all`() {
        assertNull(BrowserAddress.shown("http://alice:12/hunter@webview:9222"))
        assertNull(BrowserAddress.shown("http://alice:12?hunter@webview:9222"))
    }
}
