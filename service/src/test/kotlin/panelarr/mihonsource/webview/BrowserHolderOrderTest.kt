// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import panelarr.mihonsource.config.WebViewLimits
import panelarr.mihonsource.fixtures.FakeCdp
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** In what order [BrowserHolder] does things, at a change and when it's closed. */
class BrowserHolderOrderTest {
    private val fake = FakeCdp()
    private val holder = BrowserHolder(WebViewLimits().at(fake.url))
    private val old = holder.current!!

    @AfterTest
    fun tearDown() {
        holder.close()
        fake.close()
    }

    @Test
    fun `listeners hear of a change before the old browser's calls end`() {
        var stillUsable: Result<Unit>? = null
        holder.addListener { stillUsable = runCatching { runBlocking { old.hold {} } } }
        holder.apply(null)
        assertTrue(stillUsable!!.isSuccess, "the old browser's calls were being ended already: $stillUsable")
    }

    @Test
    fun `close also disconnects a browser that's still being let go of`() =
        runBlocking {
            val release = CountDownLatch(1)
            val connected = CompletableDeferred<CdpConnection>()
            val work =
                CoroutineScope(Dispatchers.IO).launch {
                    old.hold {
                        connected.complete(old.connection())
                        release.await()
                    }
                }
            try {
                val connection = withTimeout(WAIT_MILLIS) { connected.await() }
                holder.apply(null)
                assertTrue(connection.isOpen, "nothing was left to let go of")
                holder.close()
                assertFalse(connection.isOpen)
            } finally {
                release.countDown()
            }
            withTimeout(WAIT_MILLIS) { work.join() }
        }

    private companion object {
        const val WAIT_MILLIS = 15_000L
    }
}
