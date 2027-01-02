// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.slf4j.LoggerFactory
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** What a solver returned: clearance cookies, the user agent they're bound to, and the page. */
data class Solution(
    /** The URL the solver was asked for: [html] answers no other. [url] may differ after a redirect. */
    val requestedUrl: String,
    val url: String,
    val status: Int,
    val userAgent: String?,
    val cookies: List<SolvedCookie>,
    val html: String?,
    val solvedAtMillis: Long,
    /** False when the solver says the site showed its browser no challenge; true also when it doesn't say. */
    val challengeFound: Boolean = true,
) {
    private val refusalCounted = AtomicBoolean()

    /** True once for each round, so that the requests sharing it count as one refusal. */
    fun countRefusal(): Boolean = refusalCounted.compareAndSet(false, true)
}

@Serializable
data class SolvedCookie(
    val name: String,
    val value: String,
    val domain: String = "",
    val path: String = "/",
    val expires: Double? = null,
    val httpOnly: Boolean = false,
    val secure: Boolean = false,
)

open class SolverException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** A queued solve that wasn't run: by its turn, every request waiting for it was paused. */
class SolverPausedException : SolverException("the solver isn't asked for some minutes")

/** A request that waits for a solve. */
class SolveWaiter(
    /** True once the request was cancelled or ran into its call timeout: it waits no longer. */
    val isGone: () -> Boolean,
    /** Keeps the clearance of a solve that ends after the request stopped waiting for it. */
    val keepLate: (Solution) -> Unit,
    /** True when the request's part of the site got paused while its solve waited for its turn. */
    val isPaused: () -> Boolean = { false },
)

/**
 * Talks to FlareSolverr-compatible solvers (FlareSolverr, Byparr). Solves for the same
 * solver, host and proxy are coalesced: while one is running, other requests wait for its
 * result instead of starting their own. The clearance in that result serves them all (it is
 * bound to the client's address, hence the proxy), the page doesn't: it is one URL's, so
 * [solvePage] gets another URL's. A solver is only ever asked once at a time for a host.
 *
 * A solve belongs to the requests waiting for it. One that gives up stops waiting at once;
 * a queued solve that nobody waits for any more, or only requests that are paused by now, is
 * skipped when its turn comes. A solve the solver already has is left to finish, as the solver
 * would go on with it anyway.
 */
class SolverClient(
    private val http: OkHttpClient,
    private val metrics: panelarr.mihonsource.metrics.Metrics? = null,
) {
    private val log = LoggerFactory.getLogger(SolverClient::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    /** The solves queued or running, by what they are for. */
    private val inFlight = ConcurrentHashMap<FlightKey, Flight>()

    /** The last solve queued for each solver and host. */
    private val turns = ConcurrentHashMap<String, CompletableFuture<Unit>>()
    private val worker = Executors.newVirtualThreadPerTaskExecutor()

    /** What requests can share a solve for: a clearance when [page] is null, else that URL's page. */
    private data class FlightKey(
        val turn: String,
        val proxy: EffectiveProfile.Proxy?,
        val page: String?,
    )

    private class Flight {
        val result = CompletableFuture<Solution>()
        val waiters: MutableSet<SolveWaiter> = ConcurrentHashMap.newKeySet()

        @Volatile
        var started = false
    }

    /** Solves waiting for their turn. */
    internal fun queued(): Int = inFlight.values.count { !it.started }

    /** Solves not yet dealt with, those nobody waits for any more among them. */
    internal fun unfinished(): Int = inFlight.size

    /** Requests waiting for a solve. */
    internal fun waiting(): Int = inFlight.values.sumOf { it.waiters.size }

    /**
     * A solution with a clearance for [host]; its page may be for another URL than [url].
     * [judge] is as for [solvePage].
     */
    fun solve(
        solver: SolverSettings,
        url: String,
        host: String,
        proxy: EffectiveProfile.Proxy?,
        waiter: SolveWaiter,
        judge: (Solution) -> Unit = {},
    ): Solution {
        val key = FlightKey(hostKey(solver, host), proxy, page = null)
        return coalesced(key, solver, waiter) { request(solver, url, proxy).also(judge) }
    }

    /**
     * A solution whose page is [url]'s. Requests for the same URL through the same proxy share it.
     *
     * [judge] is told the solution of a solve this call starts, before the host's next solve
     * looks at whether it is still wanted.
     */
    fun solvePage(
        solver: SolverSettings,
        url: String,
        host: String,
        proxy: EffectiveProfile.Proxy?,
        waiter: SolveWaiter,
        judge: (Solution) -> Unit = {},
    ): Solution {
        val key = FlightKey(hostKey(solver, host), proxy, url)
        return coalesced(key, solver, waiter) { request(solver, url, proxy).also(judge) }
    }

    private fun hostKey(
        solver: SolverSettings,
        host: String,
    ) = "${solver.id}|${solver.url}|$host"

    /** Waits for the solve of [key], queueing it in its host's line if there is none yet. */
    private fun coalesced(
        key: FlightKey,
        solver: SolverSettings,
        waiter: SolveWaiter,
        solve: () -> Solution,
    ): Solution {
        var created: Flight? = null
        // Joining, and the check in [run] whether anyone still waits, exclude each other.
        val flight =
            inFlight.compute(key) { _, current ->
                (current ?: Flight().also { created = it }).also { it.waiters += waiter }
            }!!
        // One at a time for a host, first come first served.
        created?.let { new ->
            turns.compute(key.turn) { _, last ->
                (last ?: CompletableFuture.completedFuture(Unit)).handleAsync({ _, _ -> run(key, new, solver, solve) }, worker)
            }
        }
        return await(flight, waiter)
    }

    /** Runs [flight]'s solve now that its turn has come, unless no request for it wants it any more. */
    private fun run(
        key: FlightKey,
        flight: Flight,
        solver: SolverSettings,
        solve: () -> Solution,
    ) {
        var paused = false
        val wanted =
            inFlight.compute(key) { _, _ ->
                val alive = flight.waiters.filterNot { it.isGone() }
                paused = alive.isNotEmpty() && alive.all { it.isPaused() }
                flight.takeIf { alive.isNotEmpty() && !paused }
            }
        if (wanted == null) {
            val skipped = if (paused) SolverPausedException() else SolverException("nobody waits for this solve")
            flight.result.completeExceptionally(skipped)
            return
        }
        flight.started = true
        try {
            val solution = solve()
            metrics?.solve(solver.id, "ok")
            flight.result.complete(solution)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            metrics?.solve(solver.id, "error")
            flight.result.completeExceptionally(e)
        } finally {
            inFlight.remove(key, flight)
        }
    }

    /**
     * Waits for [flight] while [waiter]'s request is alive. A call's timeout and cancellation
     * only set a flag on a blocking call, so it is looked at from time to time.
     */
    @Suppress("SwallowedException") // The cause is unwrapped and rethrown.
    private fun await(
        flight: Flight,
        waiter: SolveWaiter,
    ): Solution {
        try {
            while (!waiter.isGone()) {
                try {
                    return flight.result.get(GONE_CHECK_MILLIS, TimeUnit.MILLISECONDS)
                } catch (e: TimeoutException) {
                    continue
                } catch (e: ExecutionException) {
                    // A solve skipped since the last look is no answer to the request that left it.
                    if (waiter.isGone()) break
                    val cause = e.cause
                    throw cause as? SolverException ?: SolverException("solver failed: ${cause?.message}", cause)
                }
            }
            flight.result.thenAccept(waiter.keepLate)
            throw IOException("Canceled")
        } finally {
            flight.waiters -= waiter
        }
    }

    private fun request(
        solver: SolverSettings,
        url: String,
        proxy: EffectiveProfile.Proxy?,
    ): Solution {
        val maxTimeout = Duration.ofSeconds(solver.maxTimeoutSeconds ?: DEFAULT_MAX_TIMEOUT_SECONDS)
        val body =
            buildJsonObject {
                put("cmd", "request.get")
                put("url", url)
                put("maxTimeout", maxTimeout.toMillis())
                if (proxy != null) {
                    // The clearance is bound to the client IP, so the solver must use the same proxy.
                    put(
                        "proxy",
                        buildJsonObject {
                            val scheme = if (proxy.type == java.net.Proxy.Type.SOCKS) "socks5" else "http"
                            put("url", "$scheme://${proxy.host}:${proxy.port}")
                            proxy.username?.let { put("username", it) }
                            proxy.password?.let { put("password", it) }
                        },
                    )
                }
            }
        val request =
            Request
                .Builder()
                .url(solver.url.trimEnd('/') + "/v1")
                .post(body.toString().toRequestBody(JSON))
                .build()
        val call =
            http
                .newBuilder()
                .readTimeout(maxTimeout.plusSeconds(EXTRA_WAIT_SECONDS))
                .build()
                .newCall(request)
        log.info("Asking solver '{}' to solve a challenge", solver.id)
        call.execute().use { response ->
            val text = response.body.string()
            val parsed =
                runCatching { json.decodeFromString(Response.serializer(), text) }
                    .getOrElse { throw SolverException("solver '${solver.id}' returned HTTP ${response.code} and no usable JSON") }
            if (parsed.status != "ok" || parsed.solution == null) {
                throw SolverException("solver '${solver.id}' failed: ${parsed.message ?: parsed.status}")
            }
            val s = parsed.solution
            return Solution(
                requestedUrl = url,
                url = s.url ?: url,
                status = s.status ?: 0,
                userAgent = s.userAgent,
                cookies = s.cookies,
                html = s.response,
                solvedAtMillis = System.currentTimeMillis(),
                challengeFound = parsed.message?.contains(NOT_DETECTED, ignoreCase = true) != true,
            )
        }
    }

    @Serializable
    private data class Response(
        val status: String? = null,
        val message: String? = null,
        val solution: SolutionJson? = null,
    )

    @Serializable
    private data class SolutionJson(
        val url: String? = null,
        val status: Int? = null,
        val userAgent: String? = null,
        val cookies: List<SolvedCookie> = emptyList(),
        val response: String? = null,
        val headers: JsonObject? = null,
    )

    private companion object {
        val JSON = "application/json".toMediaType()
        const val DEFAULT_MAX_TIMEOUT_SECONDS = 60L
        const val EXTRA_WAIT_SECONDS = 15L
        const val GONE_CHECK_MILLIS = 50L

        /** FlareSolverr's message is "Challenge not detected!" when there was nothing to solve. */
        const val NOT_DETECTED = "challenge not detected"
    }
}
