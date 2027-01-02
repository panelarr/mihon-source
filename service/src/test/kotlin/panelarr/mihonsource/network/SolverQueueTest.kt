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
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
        try {
            settle()
        } finally {
            executor.shutdownNow()
            site.close()
            solver.close()
        }
    }

    /**
     * Returns once the solves queued before it have ended. A host's solves run one at a time, in
     * queue order, and each one ends, saving the clearance of a solve nobody waited for, before
     * the next starts. Until then that clearance may still be written into the cookie folder,
     * which JUnit deletes after this. The callers still waiting are not covered: the tests have
     * awaited theirs.
     */
    private fun settle() {
        val settings = SolverSettings("s", "Solver", SolverSettings.Type.FLARESOLVERR, solver.url("/").toString())
        executor
            .submit<Solution> {
                solvers.solvePage(settings, site.url("/settle").toString(), site.hostName, null, SolveWaiter({ false }, {}))
            }.get(WAIT_SECONDS, TimeUnit.SECONDS)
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
    fun `a call that times out waiting for its own page frees its connection`() {
        val client = client()
        val hurried = client.newBuilder().callTimeout(OWN_PAGE_MILLIS, TimeUnit.MILLISECONDS).build()
        hold("/a", "/b")
        val a = client.start("/a")
        eventually { asked.size == 1 }
        // Joins the clearance solve of /a, then waits for the page of its own.
        val b = hurried.start("/b")
        eventually { solvers.waiting() == 2 }
        release("/a")
        assertEquals(page("/a"), a.body())

        assertFailsWith<InterruptedIOException> { b.body() }
        assertEquals(listOf("/a", "/b"), asked.toList())
        assertEquals(0, client.connectionPool.connectionCount() - client.connectionPool.idleConnectionCount())
    }

    @Test
    fun `a caller whose solve is skipped before it looks again has given up, not failed`() {
        val settings = SolverSettings("s", "Solver", SolverSettings.Type.FLARESOLVERR, solver.url("/").toString())

        fun solvePage(
            path: String,
            waiter: SolveWaiter,
        ) = solvers.solvePage(settings, site.url(path).toString(), site.hostName, null, waiter)

        fun patient() = SolveWaiter({ false }, {})
        hold("/x")
        val x = executor.submit<Solution> { solvePage("/x", patient()) }
        eventually { asked.size == 1 }
        val caller = Thread.currentThread()
        val gone = AtomicBoolean()
        lateinit var next: Future<Solution>
        // The caller's first look finds it alive. Before it starts to wait, it gives up, the
        // solver is freed and the queue has moved past its solve.
        val leaver =
            SolveWaiter(
                isGone = {
                    if (Thread.currentThread() === caller && !gone.getAndSet(true)) {
                        next = executor.submit<Solution> { solvePage("/c", patient()) }
                        eventually { solvers.queued() == 2 }
                        release("/x")
                        eventually { "/c" in asked }
                        false
                    } else {
                        gone.get()
                    }
                },
                keepLate = {},
            )

        val failure = assertFailsWith<IOException> { solvePage("/b", leaver) }

        assertFalse(failure is SolverException, "reported as a failed solve: ${failure.message}")
        assertEquals(page("/x"), x.get(WAIT_SECONDS, TimeUnit.SECONDS).html)
        assertEquals(page("/c"), next.get(WAIT_SECONDS, TimeUnit.SECONDS).html)
        assertEquals(listOf("/x", "/c"), asked.toList())
    }

    @Test
    fun `a queued solve is skipped only when every request waiting for it is paused`() {
        val failure = queuedFor(SolveWaiter({ false }, {}, isPaused = { true }), SolveWaiter({ false }, {}))

        assertEquals(listOf(null, null), failure.map { it.exceptionOrNull() })
        assertEquals(listOf("/x", "/b"), asked.toList())
    }

    @Test
    fun `a request that gave up doesn't keep a paused solve in line`() {
        // It gave up, but its own thread hasn't looked since, so it is still among those waiting.
        lateinit var leaving: Thread
        val gone =
            SolveWaiter(
                isGone = { Thread.currentThread() !== leaving },
                keepLate = {},
            )
        val failures = queuedFor(gone, SolveWaiter({ false }, {}, isPaused = { true })) { leaving = it }

        assertTrue(failures.all { it.exceptionOrNull() is SolverPausedException }, failures.toString())
        assertEquals(listOf("/x"), asked.toList())
    }

    @Test
    fun `what a solve is judged to say is known before the next one in line starts`() {
        val settings = SolverSettings("s", "Solver", SolverSettings.Type.FLARESOLVERR, solver.url("/").toString())
        val judged = AtomicBoolean()

        fun solvePage(
            path: String,
            waiter: SolveWaiter,
            judge: (Solution) -> Unit = {},
        ) = executor.submit<Result<Solution>> {
            runCatching { solvers.solvePage(settings, site.url(path).toString(), site.hostName, null, waiter, judge) }
        }
        hold("/x")
        val x = solvePage("/x", SolveWaiter({ false }, {})) { judged.set(true) }
        eventually { asked.size == 1 }
        val b = solvePage("/b", SolveWaiter({ false }, {}, isPaused = judged::get))
        eventually { solvers.queued() == 1 }
        release("/x")

        assertTrue(x.get(WAIT_SECONDS, TimeUnit.SECONDS).isSuccess)
        assertTrue(b.get(WAIT_SECONDS, TimeUnit.SECONDS).exceptionOrNull() is SolverPausedException)
        assertEquals(listOf("/x"), asked.toList())
    }

    /** How the requests of [waiters] end that share the solve of `/b`, queued behind a held one. */
    private fun queuedFor(
        vararg waiters: SolveWaiter,
        onFirst: (Thread) -> Unit = {},
    ): List<Result<Solution>> {
        val settings = SolverSettings("s", "Solver", SolverSettings.Type.FLARESOLVERR, solver.url("/").toString())

        fun solvePage(
            path: String,
            waiter: SolveWaiter,
        ) = solvers.solvePage(settings, site.url(path).toString(), site.hostName, null, waiter)
        hold("/x")
        val x = executor.submit<Solution> { solvePage("/x", SolveWaiter({ false }, {})) }
        eventually { asked.size == 1 }
        val shared =
            waiters.mapIndexed { index, waiter ->
                executor
                    .submit<Result<Solution>> {
                        if (index == 0) onFirst(Thread.currentThread())
                        runCatching { solvePage("/b", waiter) }
                    }.also { eventually { solvers.waiting() == index + 2 } }
            }
        release("/x")
        x.get(WAIT_SECONDS, TimeUnit.SECONDS)
        return shared.map { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }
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
    fun `requests through different proxies don't share a clearance`() {
        val settings = SolverSettings("s", "Solver", SolverSettings.Type.FLARESOLVERR, solver.url("/").toString())

        fun solve(
            path: String,
            proxyHost: String,
        ) = executor.submit<Solution> {
            val proxy = EffectiveProfile.Proxy(java.net.Proxy.Type.HTTP, proxyHost, PROXY_PORT, null, null)
            solvers.solve(settings, site.url(path).toString(), site.hostName, proxy, SolveWaiter({ false }, {}))
        }
        hold("/a")
        val first = solve("/a", "one.example")
        eventually { asked.size == 1 }
        val other = solve("/b", "two.example")
        val same = solve("/c", "one.example")
        // The other proxy's solve is in line behind the first: one at a time for a host.
        eventually { solvers.waiting() == 3 && solvers.queued() == 1 }
        release("/a")

        assertEquals(page("/a"), first.get(WAIT_SECONDS, TimeUnit.SECONDS).html)
        assertEquals(page("/b"), other.get(WAIT_SECONDS, TimeUnit.SECONDS).html)
        assertEquals(page("/a"), same.get(WAIT_SECONDS, TimeUnit.SECONDS).html)
        assertEquals(listOf("/a", "/b"), asked.toList())
        assertEquals(1, solvingAtOnce.get())
    }

    @Test
    fun `requests through different proxies don't share a page`() {
        val settings = SolverSettings("s", "Solver", SolverSettings.Type.FLARESOLVERR, solver.url("/").toString())

        fun solvePage(proxyHost: String) =
            executor.submit<Solution> {
                val proxy = EffectiveProfile.Proxy(java.net.Proxy.Type.HTTP, proxyHost, PROXY_PORT, null, null)
                solvers.solvePage(settings, site.url("/a").toString(), site.hostName, proxy, SolveWaiter({ false }, {}))
            }
        hold("/a")
        val first = solvePage("one.example")
        eventually { asked.size == 1 }
        val other = solvePage("two.example")
        eventually { solvers.waiting() == 2 && solvers.queued() == 1 }
        release("/a")

        assertEquals(page("/a"), first.get(WAIT_SECONDS, TimeUnit.SECONDS).html)
        assertEquals(page("/a"), other.get(WAIT_SECONDS, TimeUnit.SECONDS).html)
        assertEquals(listOf("/a", "/a"), asked.toList())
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
            // The cancelled callers end too, with whatever they got, before the next round.
            leaving.forEach { (_, pending) -> pending.result.get(WAIT_SECONDS, TimeUnit.SECONDS) }
        }
        assertEquals(1, solvingAtOnce.get())
        assertTrue(solvers.queued() == 0)
    }

    private companion object {
        const val WAIT_SECONDS = 20L
        const val POLL_MILLIS = 10L
        const val SHORT_MILLIS = 300L
        const val OWN_PAGE_MILLIS = 3_000L
        const val ROUNDS = 20
        const val CALLERS = 24
        const val PAGES = 6
        const val PROXY_PORT = 3128
    }
}
