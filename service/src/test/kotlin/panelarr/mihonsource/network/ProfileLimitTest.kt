// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.secret.SecretBox
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Calls waiting for a network profile's rate or concurrency limit. */
class ProfileLimitTest {
    @TempDir
    lateinit var dir: Path

    private val seen = Collections.synchronizedList(mutableListOf<String>())
    private val held = CountDownLatch(1)
    private val executor = Executors.newCachedThreadPool()

    private val site =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        seen += request.url.encodedPath
                        // Longer than any wait of a test: a call behind this one must give up on its own.
                        if (request.url.encodedPath == "/held") held.await(HOLD_SECONDS, TimeUnit.SECONDS)
                        return MockResponse.Builder().body("ok").build()
                    }
                }
            start()
        }

    @AfterEach
    fun close() {
        held.countDown()
        executor.shutdownNow()
        site.close()
    }

    private fun client(profile: ProfileSettings): OkHttpClient {
        val store = FileIntegrationsStore(dir)
        store.putProfile(profile)
        store.assign(1, profile.id)
        val networks =
            SourceNetworks(
                ProfileResolver(store, SecretBox.load(dir.resolve("secret.key"), null)),
                dir.resolve("cookies"),
                SolverClient(OkHttpClient()),
            )
        return networks.forSource(1).client
    }

    private fun OkHttpClient.within(millis: Long) = newBuilder().callTimeout(millis, TimeUnit.MILLISECONDS).build()

    private fun OkHttpClient.call(path: String): Call = newCall(Request.Builder().url(site.url(path)).build())

    private fun Call.start(): Future<String> = executor.submit<String> { execute().use { it.body.string() } }

    private fun Future<String>.body(): String = get(WAIT_SECONDS, TimeUnit.SECONDS)

    private fun Future<String>.failure(): Throwable? {
        val outcome = runCatching { body() }
        return assertIs<ExecutionException>(outcome.exceptionOrNull()).cause
    }

    private fun millisSince(start: Long) = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

    @Test
    fun `calls waiting for the rate limit end at their timeout and use up no slot`() {
        val client = client(ProfileSettings(id = "p", name = "P", rateLimit = RateLimitSettings(1, PERIOD_MILLIS)))
        val started = System.nanoTime()
        assertEquals("ok", client.call("/first").start().body())

        val hurried = client.within(SHORT_MILLIS)
        val failures = List(3) { hurried.call("/hurried").start() }.map { it.failure() }

        failures.forEach { assertIs<InterruptedIOException>(it) }
        assertTrue(millisSince(started) < PERIOD_MILLIS, "gave up only after ${millisSince(started)} ms")
        // The next slot is still the second one.
        assertEquals("ok", client.call("/next").start().body())
        assertTrue(millisSince(started) < 2 * PERIOD_MILLIS, "waited ${millisSince(started)} ms for a slot")
        assertEquals(listOf("/first", "/next"), seen.toList())
    }

    @Test
    fun `a call waiting for the concurrency limit ends at its timeout and takes no permit`() {
        val client = client(ProfileSettings(id = "p", name = "P", concurrency = 1))
        val busy = client.call("/held").start()
        eventually { seen.size == 1 }

        val hurried = client.within(SHORT_MILLIS).call("/hurried").start()
        assertIs<InterruptedIOException>(hurried.failure())
        assertFalse(busy.isDone)

        held.countDown()
        assertEquals("ok", busy.body())
        assertEquals("ok", client.call("/next").start().body())
        assertEquals(listOf("/held", "/next"), seen.toList())
    }

    @Test
    fun `a cancelled call stops waiting for a limit`() {
        val client = client(ProfileSettings(id = "p", name = "P", concurrency = 1))
        val busy = client.call("/held").start()
        eventually { seen.size == 1 }
        val call = client.call("/cancelled")
        val waiting = call.start()

        call.cancel()

        assertIs<IOException>(waiting.failure())
        assertFalse(busy.isDone)
        held.countDown()
        assertEquals("ok", busy.body())
    }

    private fun eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition not met; the site saw $seen" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private companion object {
        const val WAIT_SECONDS = 10L
        const val HOLD_SECONDS = 30L
        const val POLL_MILLIS = 10L
        const val SHORT_MILLIS = 300L
        const val PERIOD_MILLIS = 4_000L
    }
}
