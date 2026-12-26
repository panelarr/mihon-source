// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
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
import java.io.InterruptedIOException
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Solves waiting for their turn: callers that give up, time out, or join late. */
class SolverQueueTest {
    @TempDir
    lateinit var dir: Path

    /** Paths the solver was asked for, in order. */
    private val asked = Collections.synchronizedList(mutableListOf<String>())
    private val held = ConcurrentHashMap<String, CountDownLatch>()
    private val failing = ConcurrentHashMap.newKeySet<String>()
    private val solving = AtomicInteger()
    private val solvingAtOnce = AtomicInteger()
    private val executor = Executors.newCachedThreadPool()

    /** Challenges every request, except those for `/ok` with the solver's clearance. */
    private val site =
        server { request ->
            val path = request.url.encodedPath
            if (path == "/ok" && request.headers["Cookie"].orEmpty().contains("clear=1")) {
                MockResponse.Builder().body("site").build()
            } else {
                MockResponse
                    .Builder()
                    .code(403)
                    .addHeader("cf-mitigated", "challenge")
                    .body("challenge")
                    .build()
            }
        }

    /** Answers with a page naming the path it was asked for, once [release]d if it is held. */
    private val solver =
        server { request ->
            solvingAtOnce.accumulateAndGet(solving.incrementAndGet(), ::maxOf)
            val url =
                Json
                    .parseToJsonElement(request.body!!.utf8())
                    .jsonObject
                    .getValue("url")
                    .jsonPrimitive.content
            val path = "/" + url.substringAfterLast('/')
            asked += path
            held[path]?.await(WAIT_SECONDS, TimeUnit.SECONDS)
            val answer =
                buildJsonObject {
                    put("status", if (path in failing) "error" else "ok")
                    putJsonObject("solution") {
                        put("status", 200)
                        put("response", page(path))
                        putJsonArray("cookies") {
                            addJsonObject {
                                put("name", "clear")
                                put("value", "1")
                            }
                        }
                    }
                }
            solving.decrementAndGet()
            MockResponse.Builder().body(answer.toString()).build()
        }

    private val solvers = SolverClient(OkHttpClient())

    @AfterEach
    fun close() {
        held.values.forEach { it.countDown() }
        executor.shutdownNow()
        site.close()
        solver.close()
    }

    private fun server(response: (RecordedRequest) -> MockResponse) =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) = response(request)
                }
            start()
        }

    private fun page(path: String) = "<html><body>$path</body></html>"

    private fun client(): OkHttpClient {
        val store = FileIntegrationsStore(dir)
        store.putSolver(
            SolverSettings("s", "Solver", SolverSettings.Type.FLARESOLVERR, solver.url("/").toString(), asResponseFallback = true),
        )
        store.putProfile(ProfileSettings(id = "p", name = "P", solverId = "s"))
        store.assign(1, "p")
        val networks =
            SourceNetworks(
                ProfileResolver(store, SecretBox.load(dir.resolve("secret.key"), null)),
                dir.resolve("cookies"),
                solvers,
            )
        return networks.forSource(1).client
    }

    /** A blocking call running on its own thread, as older extensions make them. */
    private class Pending(
        val call: Call,
        val result: Future<Result<String>>,
    ) {
        fun body(): String = result.get(WAIT_SECONDS, TimeUnit.SECONDS).getOrThrow()

        fun cancel() {
            call.cancel()
            assertFailsWith<java.io.IOException> { body() }
        }
    }

    private fun OkHttpClient.start(path: String): Pending {
        val call = newCall(Request.Builder().url(site.url(path)).build())
        val result =
            executor.submit<Result<String>> {
                runCatching { call.execute().use { it.body.string() } }
                    .also { assertFalse(Thread.currentThread().isInterrupted) }
            }
        return Pending(call, result)
    }

    private fun hold(vararg paths: String) = paths.forEach { held[it] = CountDownLatch(1) }

    private fun release(path: String) = held.getValue(path).countDown()

    private fun eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition not met; solver was asked for $asked" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    /**
     * Leaves the solver busy with the page of `/x`, so that what follows has to queue. `/a`'s
     * solve comes first: it gets `/x` past the clearance solve to one of its own page.
     */
    private fun OkHttpClient.busy(): List<Pending> {
        hold("/a", "/x")
        val a = start("/a")
        eventually { asked.size == 1 }
        val x = start("/x")
        eventually { solvers.waiting() == 2 }
        release("/a")
        assertEquals(page("/a"), a.body())
        eventually { asked.size == 2 }
        return listOf(x)
    }

    @Test
    fun `a queued solve whose caller cancelled is skipped`() {
        val client = client()
        val (x) = client.busy()
        val b = client.start("/b")
        eventually { solvers.queued() == 1 }

        b.cancel()
        release("/x")

        assertEquals(page("/x"), x.body())
        assertEquals(page("/d"), client.start("/d").body())
        assertEquals(page("/b"), client.start("/b").body())
        assertEquals(listOf("/a", "/x", "/d", "/b"), asked.toList())
    }

    @Test
    fun `a queued solve shared with a live caller is not skipped`() {
        val client = client()
        val (x) = client.busy()
        val first = client.start("/b")
        eventually { solvers.queued() == 1 }
        val second = client.start("/b")
        eventually { solvers.waiting() == 3 }

        first.cancel()
        release("/x")

        assertEquals(page("/x"), x.body())
        assertEquals(page("/b"), second.body())
        assertEquals(listOf("/a", "/x", "/b"), asked.toList())
    }

    @Test
    fun `a caller joining after the last one left keeps the queued solve`() {
        val client = client()
        val (x) = client.busy()
        val first = client.start("/b")
        eventually { solvers.queued() == 1 }
        first.cancel()

        val second = client.start("/b")
        eventually { solvers.waiting() == 2 }
        release("/x")

        assertEquals(page("/x"), x.body())
        assertEquals(page("/b"), second.body())
        assertEquals(listOf("/a", "/x", "/b"), asked.toList())
    }

    @Test
    fun `waiting calls end at their timeout while the solve goes on`() {
        val client = client()
        val hurried = client.newBuilder().callTimeout(SHORT_MILLIS, TimeUnit.MILLISECONDS).build()
        hold("/a")

        // The call that started the solve, and one that joined it.
        val first = hurried.start("/a")
        eventually { asked.size == 1 }
        assertFailsWith<InterruptedIOException> { first.body() }
        val patient = client.start("/a")
        assertFailsWith<InterruptedIOException> { hurried.start("/a").body() }
        assertFalse(patient.result.isDone)
        release("/a")

        assertEquals(page("/a"), patient.body())
        assertEquals(page("/d"), client.start("/d").body())
        assertEquals(listOf("/a", "/d"), asked.toList())
    }

    @Test
    fun `the clearance of a solve nobody waited out is kept`() {
        val client = client()
        hold("/a")
        val a = client.start("/a")
        eventually { asked.size == 1 }

        a.cancel()
        release("/a")

        eventually { client.cookieJar.loadForRequest(site.url("/ok")).isNotEmpty() }
        assertEquals("site", client.start("/ok").body())
        assertEquals(listOf("/a"), asked.toList())
    }

    @Test
    fun `a failed solve lets the next one run`() {
        val client = client()
        val (x) = client.busy()
        failing += "/x"
        val b = client.start("/b")
        eventually { solvers.queued() == 1 }
        release("/x")

        assertFailsWith<ChallengeException> { x.body() }
        assertEquals(page("/b"), b.body())
    }

    @Test
    fun `callers that give up at any moment never cost another its page`() {
        val client = client()
        val random = Random(1)
        repeat(ROUNDS) {
            val calls = List(CALLERS) { i -> "/p${i % PAGES}".let { path -> path to client.start(path) } }
            val (leaving, staying) = calls.shuffled(random).partition { random.nextBoolean() }
            leaving.forEach { (_, pending) ->
                Thread.sleep(random.nextLong(2))
                pending.call.cancel()
            }
            staying.forEach { (path, pending) -> assertEquals(page(path), pending.body()) }
        }
        assertEquals(1, solvingAtOnce.get())
        assertTrue(solvers.queued() == 0)
    }

    private companion object {
        const val WAIT_SECONDS = 20L
        const val POLL_MILLIS = 10L
        const val SHORT_MILLIS = 300L
        const val ROUNDS = 20
        const val CALLERS = 24
        const val PAGES = 6
    }
}
