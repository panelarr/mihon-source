// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.fixtures

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Something at a browser's address whose answer never ends: a byte at a time, often enough
 * that no single read times out.
 */
class TrickleServer : AutoCloseable {
    private val server = MockWebServer()

    /** Requests received. */
    val requests = AtomicInteger()

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.incrementAndGet()
                    return MockResponse
                        .Builder()
                        .body("x".repeat(BODY))
                        .throttleBody(1, 1, TimeUnit.SECONDS)
                        .build()
                }
            }
        server.start()
    }

    val url: String get() = "http://${server.hostName}:${server.port}"

    override fun close() = server.close()

    private companion object {
        const val BODY = 1000
    }
}
