// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.AsyncTimeout
import panelarr.mihonsource.compat.ImageWork
import panelarr.mihonsource.compat.SourceCaller
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The networking of one source: an [OkHttpClient] whose proxy, cookies, user agent, rate
 * limit, concurrency, timeouts and challenge solver all follow that source's current
 * network profile.
 *
 * The client is created once, possibly before the source's id is known (extensions build
 * their clients in constructors). Everything profile-dependent is therefore looked up
 * when a request or connection is made, through [sourceId]. The client also has its own
 * connection pool, so a connection opened through one source's proxy is never reused by
 * another source.
 */
class SourceNetwork(
    private val sourceId: () -> Long?,
    private val networks: SourceNetworks,
) : NetworkHelper.Backend {
    private val log = org.slf4j.LoggerFactory.getLogger(SourceNetwork::class.java)
    private val pool = ConnectionPool()
    private val clearances = ClearanceTrials(sourceId)
    private var cachedVersion = -1L

    @Volatile
    private var cached: EffectiveProfile = EffectiveProfile.DIRECT
    private var sourceLimiter: RateLimiter? = null
    private val hostLimiters = ConcurrentHashMap<String, RateLimiter>()
    private var concurrency: ConcurrencyLimit? = null

    /** The profile in effect now. */
    fun profile(): EffectiveProfile {
        val version = networks.version.get()
        if (version != cachedVersion) {
            synchronized(this) {
                if (version != cachedVersion) {
                    val previous = cached
                    val id = sourceId()
                    cached = id?.let(networks::resolve) ?: networks.defaultProfile()
                    cachedVersion = version
                    id?.let { networks.register(it, this) }
                    if (previous.proxy != cached.proxy) pool.evictAll()
                }
            }
        }
        return cached
    }

    /** The user agent this source sends unless an extension sets its own. */
    override fun userAgent(): String {
        val profile = profile()
        return when (profile.userAgentMode) {
            UserAgentMode.FIXED -> profile.userAgent?.takeIf { it.isNotBlank() } ?: UserAgents.DEFAULT
            UserAgentMode.RANDOM_DESKTOP -> UserAgents.desktopFor(sourceId() ?: 0)
            UserAgentMode.FROM_SOLVER, UserAgentMode.DEFAULT -> UserAgents.DEFAULT
        }
    }

    /**
     * The user agent for requests to [host] that don't set their own: a solver's for a host it
     * answered for (clearance cookies only work with it), unless the profile pins one.
     */
    fun userAgentFor(host: String): String {
        val solverAgent = clearances.agentFor(host, jar())
        return if (solverAgent != null && profile().userAgentMode != UserAgentMode.FIXED) solverAgent else userAgent()
    }

    override val cookieJar: CookieJar =
        object : CookieJar {
            override fun saveFromResponse(
                url: HttpUrl,
                cookies: List<Cookie>,
            ) = jar().saveFromResponse(url, cookies)

            override fun loadForRequest(url: HttpUrl): List<Cookie> = jar().loadForRequest(url)
        }

    /** The cookie jar in use now (the source's own, or a shared one). */
    fun jar(): FileCookieJar = networks.cookieJar(sourceId(), profile().sharedCookieJar)

    /**
     * Interceptor class names matter: some extensions check that the client has interceptors
     * named UncaughtExceptionInterceptor, UserAgentInterceptor and CloudflareInterceptor,
     * as Mihon's client has, and move the last one to the end.
     */
    override val client: OkHttpClient by lazy {
        networks.base
            .newBuilder()
            .connectionPool(pool)
            .proxySelector(ProfileProxySelector())
            .proxyAuthenticator(ProxyAuth())
            // Authenticated SOCKS5 is done by our own sockets (see Socks5), the rest by OkHttp.
            .socketFactory(Socks5.SocketFactory { profile().proxy })
            .dns(Socks5.ProxyDns { profile().proxy })
            .cookieJar(cookieJar)
            .eventListenerFactory { call ->
                ImageCalls.created(call)
                LastAnswer.listeners.create(call)
            }.addInterceptor(SourceCallerInterceptor())
            .addInterceptor(UncaughtExceptionInterceptor())
            .addInterceptor(TimeoutInterceptor())
            .addInterceptor(UserAgentInterceptor())
            .addInterceptor(LimitInterceptor())
            .addInterceptor(CloudflareInterceptor())
            .build()
    }

    /**
     * Marks the request's thread as working for this source while the request runs, so an
     * extension interceptor that opens a WebView or uses `CookieManager` acts for this source,
     * also on OkHttp's own threads (async calls). The same goes for the memory its pictures take.
     */
    private inner class SourceCallerInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response =
            // Cookies this exchange stores after a clear are the cleared login's, and are refused.
            CookieClears.during {
                val id = sourceId()
                ImageCalls.during(chain.call(), id) {
                    if (id == null) chain.proceed(chain.request()) else SourceCaller.with(id) { chain.proceed(chain.request()) }
                }
            }
    }

    /** Turns unexpected exceptions into IOExceptions, so OkHttp's async calls report them. */
    private class UncaughtExceptionInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response =
            try {
                chain.proceed(chain.request())
            } catch (e: IOException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                throw IOException(ImageCalls.explain(e))
            }
    }

    private inner class TimeoutInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response = timeouts(chain)
    }

    private inner class UserAgentInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response = headers(chain)
    }

    private inner class LimitInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response = limits(chain)
    }

    /** Passes anti-bot challenges with the profile's solver, if it has one. */
    private inner class CloudflareInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response = solver(chain)
    }

    private fun timeouts(chain: Interceptor.Chain): Response {
        val profile = profile()
        var next = chain
        profile.connectTimeout?.let { next = next.withConnectTimeout(it.toMillis().toInt(), TimeUnit.MILLISECONDS) }
        profile.readTimeout?.let {
            next =
                next
                    .withReadTimeout(
                        it.toMillis().toInt(),
                        TimeUnit.MILLISECONDS,
                    ).withWriteTimeout(it.toMillis().toInt(), TimeUnit.MILLISECONDS)
        }
        profile.callTimeout?.let { restartCallTimeout(chain.call(), it) }
        return next.proceed(chain.request())
    }

    /**
     * OkHttp starts a call's timer before any interceptor runs, and setting a new duration
     * leaves a running timer as it is, so the timer is started again. It still covers the
     * reading of the body.
     */
    private fun restartCallTimeout(
        call: Call,
        timeout: Duration,
    ) {
        val timer = call.timeout() as AsyncTimeout
        if (timer.exit()) throw InterruptedIOException("timeout")
        timer.timeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
        timer.enter()
    }

    private fun headers(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val profile = profile()
        val builder = request.newBuilder()
        val current = request.header(USER_AGENT)
        // Only replace user agents we handed out ourselves; an extension's own choice wins.
        if (current == null || UserAgents.isOurs(current)) {
            // Clearance cookies only work with the user agent they were issued for, so once a
            // solver has answered for this host its agent is used unless the profile pins one.
            builder.header(USER_AGENT, userAgentFor(request.url.host))
        }
        profile.headers.forEach { (name, value) -> if (request.header(name) == null) builder.header(name, value) }
        return chain.proceed(builder.build())
    }

    private fun limits(chain: Interceptor.Chain): Response {
        val profile = profile()
        // A call out of time or cancelled stops waiting: OkHttp reports either from "Canceled".
        val gone = chain.call()::isCanceled
        val permits = concurrencyFor(profile.concurrency)
        if (permits?.acquire(gone) == false) throw IOException("Canceled")
        val given = AtomicBoolean()
        val giveBack = { if (given.compareAndSet(false, true)) permits?.release() }
        // By then the site has answered: others may ask it meanwhile.
        ImageWork.current()?.beforeWaiting(giveBack)
        try {
            profile.rateLimit?.let { limit ->
                if (!limiterFor(limit, chain.request().url.host).acquire(gone)) throw IOException("Canceled")
            }
            return chain.proceed(chain.request())
        } finally {
            giveBack()
        }
    }

    @Synchronized
    private fun concurrencyFor(limit: Int): ConcurrencyLimit? {
        if (limit <= 0) return null
        return concurrency?.takeIf { it.permits == limit } ?: ConcurrencyLimit(limit).also { concurrency = it }
    }

    @Synchronized
    private fun limiterFor(
        settings: RateLimitSettings,
        host: String,
    ): RateLimiter {
        if (settings.perHost) {
            val existing = hostLimiters[host]
            if (existing != null && existing.matches(settings)) return existing
            return RateLimiter.of(settings).also { hostLimiters[host] = it }
        }
        val existing = sourceLimiter
        if (existing != null && existing.matches(settings)) return existing
        return RateLimiter.of(settings).also { sourceLimiter = it }
    }

    private fun solver(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val call = chain.call()
        val response = chain.proceed(request)
        val host = request.url.host
        val profile = profile()
        val solver = solverFor(call, response, host, profile)
        if (solver == null) {
            LastAnswer.note(call, response, LastAnswer.Way.DIRECT)
            return response
        }
        response.close()

        val copyable = SolverCopy.couldAnswer(request)
        val site = SolverPauses.Site(solver.id, solver.url, profile.proxy, host)
        val part = SolverPauses.Part(site, SolverPauses.pathPart(request.url).takeIf { copyable })
        val url = request.url.toString()
        val round = Round(call, solver, profile.proxy, part, url)
        val copyWanted = solver.asResponseFallback && copyable
        refusePaused(round, copyWanted)
        val solution =
            solved(round, copyWanted) { waiter ->
                // Noted as the round ends, before the next one in line. Whether it counts is known after the retry.
                networks.solvers.solve(solver, url, host, profile.proxy, waiter) {
                    if (copyWanted && isPageError(it)) networks.solverPauses.mayBeErrorObject(round.part, round.url)
                }
            }

        clearances.begin(solution, request.url, jar())
        // Whether the clearance is worth keeping. Without an answer that can't be told.
        var passed = solution.challengeFound
        try {
            val retry =
                request
                    .newBuilder()
                    .apply { solution.userAgent?.let { header(USER_AGENT, it) } }
                    .build()
            val retried = chain.proceed(retry)
            passed = !Challenges.isChallenge(retried) && (solution.challengeFound || !Challenges.isCandidate(retried))
            if (passed) networks.solverPauses.passed(round.part.site)
            if (!Challenges.isChallenge(retried)) {
                networks.solverPauses.copyNotNeeded(round.part, round.url)
                if (!passed) pause(round, solution, errorObject = SolverCopy.isError(retried))
                LastAnswer.note(call, retried, LastAnswer.Way.AFTER_SOLVING)
                return retried
            }
            retried.close()
            return copy(round, retry, solution, copyWanted)
        } finally {
            clearances.end(host, passed)
        }
    }

    /** One request's way through the solver. */
    private class Round(
        val call: Call,
        val solver: SolverSettings,
        val proxy: EffectiveProfile.Proxy?,
        val part: SolverPauses.Part,
        val url: String,
    )

    /** After a round that found no challenge and got the request no answer. */
    private fun pause(
        round: Round,
        solution: Solution,
        errorObject: Boolean,
    ) {
        if (errorObject) {
            networks.solverPauses.foundNothing(round.part)
        } else if (solution.countRefusal()) {
            networks.solverPauses.refused(round.part, round.url)
        }
    }

    /** Whether the round found no challenge and its copy is an error object that may be about one page. */
    private fun isPageError(solution: Solution) = !solution.challengeFound && SolverCopy.isPageError(solution)

    private fun refusePaused(
        round: Round,
        copyWanted: Boolean,
    ) {
        if (networks.solverPauses.isPaused(round.part, round.url, copyWanted)) throw pausedFailure(round)
    }

    private fun pausedFailure(round: Round) =
        ChallengeException(
            "${round.part.site.host} answered with an anti-bot challenge; the solver found none there a short while ago, " +
                "so it isn't asked again for some minutes",
        )

    /**
     * The solver's own copy as the answer to [retry], which the site still challenges with
     * [solution]'s clearance. Fails, saying why, when a copy can't answer it.
     */
    private fun copy(
        round: Round,
        retry: Request,
        solution: Solution,
        copyWanted: Boolean,
    ): Response {
        val url = retry.url.toString()
        // A shared solve may have fetched another URL's page; this one then needs its own.
        val own =
            if (!copyWanted || solution.requestedUrl == url) {
                solution
            } else {
                refusePaused(round, copyWanted = true)
                // Noted as the round ends, so that the next one in line already knows.
                solved(round, copyWanted = true) { waiter ->
                    networks.solvers.solvePage(round.solver, url, round.part.site.host, round.proxy, waiter) {
                        if (isPageError(it)) networks.solverPauses.errorObject(round.part, round.url)
                    }
                }
            }
        val problem = if (copyWanted) SolverCopy.problem(retry, own) else "the solver's own copy can't answer this request"
        if (problem == null) {
            val response = SolverCopy.response(retry, own)
            if (response.isSuccessful) networks.solverPauses.copyUsed(round.part, round.url)
            LastAnswer.note(round.call, response, LastAnswer.Way.SOLVER_COPY)
            return response
        }
        // Where no copy would be used, the round that left the request challenged says enough.
        if (!own.challengeFound) {
            if (copyWanted && SolverCopy.isPageError(own)) {
                networks.solverPauses.errorObject(round.part, round.url)
            } else {
                pause(round, own, errorObject = !copyWanted || SolverCopy.isError(own))
            }
        }
        val found = if (own.challengeFound) "" else " (it found no challenge)"
        throw ChallengeException("${round.part.site.host} still answers with an anti-bot challenge after asking the solver$found; $problem")
    }

    /**
     * Runs [solve] for [round], unless the pause that [refusePaused] looks at began while it
     * waited in line. The clearance of one that ends after the request gave up is kept.
     */
    @Suppress("SwallowedException") // Says nothing beyond what pausedFailure does.
    private fun solved(
        round: Round,
        copyWanted: Boolean,
        solve: (SolveWaiter) -> Solution,
    ): Solution {
        val url = round.call.request().url
        // Taken now for a late solve: by then the source and its jar may have been deleted.
        val jarNow = jar()
        val waiter =
            SolveWaiter(
                isGone = round.call::isCanceled,
                keepLate = { if (it.challengeFound) clearances.keep(it, url, jarNow) },
                isPaused = { networks.solverPauses.isPaused(round.part, round.url, copyWanted) },
            )
        try {
            return solve(waiter)
        } catch (e: SolverPausedException) {
            throw pausedFailure(round)
        } catch (e: SolverException) {
            throw ChallengeException("challenge on ${round.part.site.host} not solved: ${e.message}", e)
        }
    }

    /**
     * The solver to pass [response]'s challenge with, or null when it isn't a challenge.
     * Fails when it is one but the source's profile has no solver.
     */
    private fun solverFor(
        call: Call,
        response: Response,
        host: String,
        profile: EffectiveProfile,
    ): SolverSettings? {
        if (!Challenges.isCandidate(response)) return null
        if (!Challenges.isChallenge(response)) {
            // Kept so a blocked source can be diagnosed: was it a challenge we didn't recognize?
            val solverAgent = clearances.agentFor(host, jar()) != null
            val remark = "not recognized as a challenge, solver's user agent in use: $solverAgent"
            // A source call logs it when it ends; nothing else reports other requests.
            if (!LastAnswer.remark(call, response, remark)) {
                log.info(
                    "HTTP {} from {} (Server: {}, Content-Type: {}, solver's user agent in use: {}) " +
                        "doesn't look like a challenge; not solving",
                    response.code,
                    host,
                    response.header("Server") ?: "none",
                    response.header("Content-Type") ?: "none",
                    solverAgent,
                )
            }
            return null
        }
        return profile.solver ?: run {
            response.close()
            val id = profile.profileId ?: "none"
            if (!LastAnswer.remark(call, response, "a challenge, but the network profile ($id) has no solver")) {
                log.info("Challenge from {} for source {}, but its network profile ({}) has no solver", host, sourceId() ?: "?", id)
            }
            throw ChallengeException(
                "$host answered with an anti-bot challenge; add a solver to a network profile and assign it to this source " +
                    "(or make it the default profile)",
            )
        }
    }

    private inner class ProfileProxySelector : ProxySelector() {
        override fun select(uri: URI?): List<java.net.Proxy> {
            val proxy = profile().proxy ?: return listOf(java.net.Proxy.NO_PROXY)
            // Our sockets tunnel through an authenticated SOCKS5 proxy themselves.
            if (Socks5.handles(proxy)) return listOf(java.net.Proxy.NO_PROXY)
            return listOf(java.net.Proxy(proxy.type, InetSocketAddress.createUnresolved(proxy.host, proxy.port)))
        }

        override fun connectFailed(
            uri: URI?,
            sa: SocketAddress?,
            ioe: IOException?,
        ) = Unit
    }

    private inner class ProxyAuth : Authenticator {
        override fun authenticate(
            route: okhttp3.Route?,
            response: Response,
        ): Request? {
            val proxy = profile().proxy ?: return null
            val username = proxy.username ?: return null
            if (response.request.header(PROXY_AUTHORIZATION) != null) return null // Credentials were rejected.
            return response.request
                .newBuilder()
                .header(PROXY_AUTHORIZATION, Credentials.basic(username, proxy.password.orEmpty()))
                .build()
        }
    }

    private companion object {
        const val USER_AGENT = "User-Agent"
        const val PROXY_AUTHORIZATION = "Proxy-Authorization"
    }
}

/** A request was blocked by an anti-bot challenge that couldn't be passed. */
class ChallengeException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Creates [SourceNetwork]s and holds what they share: the base client (dispatcher and
 * defaults), cookie jars, the solver client, and the profile resolver.
 */
class SourceNetworks(
    private val resolver: ProfileResolver,
    private val cookieDir: java.nio.file.Path,
    val solvers: SolverClient,
    val base: OkHttpClient = defaultBase(),
    internal val solverPauses: SolverPauses = SolverPauses(),
) {
    /** Bumped on every configuration change, so networks re-resolve their profile. */
    val version = AtomicLong()
    private val jars = ConcurrentHashMap<String, FileCookieJar>()

    /** The latest network made for each source id, so code outside its client can use its state. */
    private val live = ConcurrentHashMap<Long, SourceNetwork>()

    internal fun register(
        sourceId: Long,
        network: SourceNetwork,
    ) {
        live[sourceId] = network
    }

    /** The network of [sourceId]: the one its extension uses, or a fresh one before it made any request. */
    fun forSource(sourceId: Long): SourceNetwork = live[sourceId] ?: create { sourceId }

    fun configurationChanged() {
        version.incrementAndGet()
    }

    fun create(sourceId: () -> Long?): SourceNetwork = SourceNetwork(sourceId, this)

    /** Network for code that isn't tied to a source (e.g. extension helpers using a global client). */
    val global: SourceNetwork by lazy { create { null } }

    fun resolve(sourceId: Long): EffectiveProfile = resolver.resolve(sourceId)

    /** Profile for clients whose source isn't known (global helpers). */
    fun defaultProfile(): EffectiveProfile = EffectiveProfile.DIRECT

    fun cookieJar(
        sourceId: Long?,
        shared: String?,
    ): FileCookieJar {
        val name =
            when {
                shared != null -> "shared-${shared.filter { it.isLetterOrDigit() || it == '-' }}"
                sourceId != null -> sourceId.toString()
                else -> "global"
            }
        return jarNamed(name)
    }

    private fun jarNamed(name: String) = jars.computeIfAbsent(name) { FileCookieJar(cookieDir.resolve("$it.json")) }

    /** Deletes a source's own cookie jar, and the user agents it got into shared ones. */
    fun deleteCookies(sourceId: Long) {
        live.remove(sourceId)
        // A WebView still open may hold the jar: its last sync mustn't write the file again.
        jars.remove(sourceId.toString())?.discard()
        java.nio.file.Files
            .deleteIfExists(cookieDir.resolve("$sourceId.json"))
        cookieDir
            .toFile()
            .list()
            .orEmpty()
            .filter { it.startsWith("shared-") && it.endsWith(".json") }
            .forEach { file -> jarNamed(file.removeSuffix(".json")).agents.forget { it.startsWith("$sourceId/") } }
    }

    companion object {
        private const val DEFAULT_TIMEOUT_SECONDS = 30L
        private const val CALL_TIMEOUT_MINUTES = 2L
        private const val MAX_REQUESTS = 256
        private const val MAX_REQUESTS_PER_HOST = 16

        fun defaultBase(): OkHttpClient =
            OkHttpClient
                .Builder()
                .connectTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(CALL_TIMEOUT_MINUTES, TimeUnit.MINUTES)
                .dispatcher(
                    okhttp3.Dispatcher().apply {
                        maxRequests = MAX_REQUESTS
                        maxRequestsPerHost = MAX_REQUESTS_PER_HOST
                    },
                ).build()
    }
}
