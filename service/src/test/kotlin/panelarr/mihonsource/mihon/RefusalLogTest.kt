// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.google.rpc.RetryInfo
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import io.grpc.StatusException
import io.grpc.protobuf.StatusProto
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import panelarr.mihonsource.extension.ExtensionManager
import panelarr.mihonsource.extension.ExtensionRecord
import panelarr.mihonsource.network.ChallengeException
import panelarr.mihonsource.network.FileIntegrationsStore
import panelarr.mihonsource.network.ProfileResolver
import panelarr.mihonsource.network.Refusal
import panelarr.mihonsource.network.SolverClient
import panelarr.mihonsource.network.SourceNetworks
import panelarr.mihonsource.secret.SecretBox
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RefusalLogTest {
    @TempDir
    lateinit var dir: Path

    private val site = MockWebServer().apply { start() }
    private val logger = LoggerFactory.getLogger("panelarr.mihonsource") as Logger
    private val logs = ListAppender<ILoggingEvent>()

    private object Pages : Source {
        override val id = 7L
        override val name = "Pages"
        override val supportsLatest = false

        override suspend fun getPopularManga(page: Int): MangasPage = TODO()

        override suspend fun getLatestUpdates(page: Int): MangasPage = TODO()

        override suspend fun getSearchManga(
            page: Int,
            query: String,
            filters: FilterList,
        ): MangasPage = TODO()

        override suspend fun getMangaUpdate(
            manga: SManga,
            chapters: List<SChapter>,
            fetchDetails: Boolean,
            fetchChapters: Boolean,
        ): SMangaUpdate = TODO()

        override suspend fun getPageList(chapter: SChapter): List<Page> = TODO()
    }

    private val sources by lazy {
        MihonSources(ExtensionManager(dir, { _, _, _ -> emptyList() }))
    }
    private val source =
        MihonSource(
            Pages,
            ExtensionRecord(
                pkgName = "panelarr.testext.pages",
                name = "Pages",
                versionName = "1",
                versionCode = 1,
                libVersion = "1.6",
                format = ExtensionRecord.Format.JAR,
                classNames = emptyList(),
                nsfw = false,
                sha256 = "",
                origin = ExtensionRecord.Origin.Upload("pages.jar"),
                installedAt = "",
            ),
        )
    private val client by lazy {
        SourceNetworks(
            ProfileResolver(FileIntegrationsStore(dir), SecretBox.load(dir.resolve("secret.key"), null)),
            dir.resolve("cookies"),
            SolverClient(OkHttpClient()),
        ).forSource(source.id)
            .client
    }

    @BeforeEach
    fun capture() {
        logs.start()
        logger.addAppender(logs)
    }

    @AfterEach
    fun close() {
        logger.detachAppender(logs)
        site.close()
    }

    private fun answer(
        code: Int,
        vararg headers: Pair<String, String>,
    ) {
        val response = MockResponse.Builder().code(code).body("secret-body")
        headers.forEach { (name, value) -> response.setHeader(name, value) }
        site.enqueue(response.build())
    }

    private suspend fun get(path: String = "/api/pages"): Response = client.newCall(Request.Builder().url(site.url(path)).build()).await()

    /** A call that fails as Mihon's own requests do on an error status. */
    private fun refused(
        path: String = "/api/pages",
        operation: String = "pages",
    ): StatusException =
        assertFailsWith<StatusException> {
            runBlocking {
                sources.call(source, operation) {
                    get(path).use { if (!it.isSuccessful) throw HttpException(it.code) }
                }
            }
        }

    private fun retrySeconds(status: StatusException): Long =
        StatusProto
            .fromThrowable(status)!!
            .detailsList
            .single { it.`is`(RetryInfo::class.java) }
            .unpack(RetryInfo::class.java)
            .retryDelay
            .seconds

    private fun warnings() = logs.list.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage }

    @Test
    fun `a refused call logs one line with the answer and nothing private`() {
        answer(
            429,
            "Server" to "edge",
            "Content-Type" to "text/plain",
            "Retry-After" to "120",
            "cf-mitigated" to "block",
            "Set-Cookie" to "session=secret-set",
            "X-Other" to "secret-other",
        )
        val url =
            site
                .url("/api/chapter/q7Xk2mPz9RtW4vLn8sYd/pages?token=secret-query#secret-fragment")
                .newBuilder()
                .username("secret-user")
                .password("secret-password")
                .build()
        val request =
            Request
                .Builder()
                .url(url)
                .header("Cookie", "a=secret-cookie")
                .header("Authorization", "Bearer secret-token")
                .header("X-Key", "secret-header")
                .post("secret-sent".toRequestBody())
                .build()
        val status =
            assertFailsWith<StatusException> {
                runBlocking {
                    sources.call(source, "pages") {
                        client.newCall(request).await().use { throw HttpException(it.code) }
                    }
                }
            }

        assertEquals("RATE_LIMITED", SourceErrors.outcome(status))
        assertEquals(120, retrySeconds(status))
        assertEquals(
            listOf(
                "Source 7 pages: POST ${site.hostName}/api/chapter/*/pages answered HTTP 429 " +
                    "(Server: edge; Content-Type: text/plain; Retry-After: 120; cf-mitigated: block)",
            ),
            warnings(),
        )
        assertTrue(logs.list.none { "secret" in it.formattedMessage }, logs.list.toString())
    }

    @Test
    fun `Retry-After is passed on as seconds, from a date too, capped, and the default without one`() {
        fun date(at: ZonedDateTime) = DateTimeFormatter.RFC_1123_DATE_TIME.format(at)
        val now = ZonedDateTime.now(ZoneOffset.UTC).withNano(0)
        val cases =
            listOf(
                listOf("Retry-After" to "90") to 90L,
                // Counted from the site's own clock, here a day behind.
                listOf("Date" to date(now.minusDays(1)), "Retry-After" to date(now.minusDays(1).plusSeconds(600))) to 600L,
                listOf("Retry-After" to "999999") to Refusal.MAX_RETRY_SECONDS,
                listOf("Retry-After" to "99999999999999999999") to Refusal.MAX_RETRY_SECONDS,
                listOf("Retry-After" to "0") to 30L,
                listOf("Date" to date(now), "Retry-After" to date(now.minusMinutes(1))) to 30L,
                listOf("Retry-After" to "soon") to 30L,
                listOf("Retry-After" to "-5") to 30L,
                emptyList<Pair<String, String>>() to 30L,
            )
        for ((headers, seconds) in cases) {
            answer(429, *headers.toTypedArray())
            assertEquals(seconds, retrySeconds(refused()), headers.toString())
        }
    }

    @Test
    fun `an extension's own error for the status gets the site's wait too`() {
        answer(429, "Retry-After" to "45")
        val status =
            assertFailsWith<StatusException> {
                runBlocking {
                    sources.call(source, "pages") {
                        get().close()
                        throw SerializationException("unexpected token")
                    }
                }
            }
        assertEquals("RATE_LIMITED", SourceErrors.outcome(status))
        assertEquals(45, retrySeconds(status))
        assertEquals(1, warnings().count { "answered HTTP 429" in it }, warnings().toString())

        // Any other error of its own keeps its mapping, and the refusal is still logged.
        logs.list.clear()
        answer(502)
        assertFailsWith<StatusException> {
            runBlocking {
                sources.call(source, "search") {
                    get().close()
                    throw IOException("no luck")
                }
            }
        }
        assertEquals(1, warnings().count { "answered HTTP 502" in it }, warnings().toString())
    }

    @Test
    fun `an answer the extension gets over is no warning`() {
        answer(429, "Retry-After" to "1")
        forbidden()
        answer(200)
        runBlocking {
            sources.call(source, "pages") {
                get().close()
                get().close()
                get().close()
            }
        }
        assertEquals(emptyList(), warnings())
        // The 403 that may have been a challenge is noted; it is no warning.
        assertEquals(listOf(unrecognized("pages", "/api/pages")), notes())
    }

    private fun notes() = logs.list.filter { it.level == Level.INFO }.map { it.formattedMessage }

    private fun unrecognized(
        operation: String,
        path: String,
    ) = "Source 7 $operation: GET ${site.hostName}$path answered HTTP 403 (Server: edge; Content-Type: text/plain); " +
        "not recognized as a challenge, solver's user agent in use: false"

    private fun forbidden() = answer(403, "Server" to "edge", "Content-Type" to "text/plain")

    @Test
    fun `an unrecognized 403 the extension swallows is noted, and repeats are counted`() {
        repeat(3) {
            forbidden()
            runBlocking { sources.call(source, "pages") { get().close() } }
        }
        assertEquals(emptyList(), warnings())
        assertEquals(listOf(unrecognized("pages", "/api/pages")), notes())
    }

    @Test
    fun `an unrecognized 403 is noted when the call fails on the extension's own error after a 200`() {
        forbidden()
        answer(200)
        assertFailsWith<StatusException> {
            runBlocking {
                sources.call(source, "pages") {
                    get("/first").close()
                    get().close()
                    throw SerializationException("unexpected token")
                }
            }
        }
        assertEquals(listOf(unrecognized("pages", "/first")), notes())
        assertTrue(warnings().none { "answered HTTP" in it }, warnings().toString())
    }

    @Test
    fun `an unrecognized 403 is noted when the call fails on a later 404`() {
        forbidden()
        answer(404)
        assertFailsWith<StatusException> {
            runBlocking {
                sources.call(source, "pages") {
                    get("/first").close()
                    get().use { throw HttpException(it.code) }
                }
            }
        }
        assertEquals(listOf(unrecognized("pages", "/first")), notes())
        assertEquals(listOf("Source 7 pages: GET ${site.hostName}/api/pages answered HTTP 404"), warnings())
    }

    @Test
    fun `an unrecognized 403 is noted when the caller gives up on the call`() {
        forbidden()
        runBlocking {
            val answered = CompletableDeferred<Unit>()
            val job =
                launch {
                    sources.call(source, "pages") {
                        get().close()
                        answered.complete(Unit)
                        awaitCancellation()
                    }
                }
            answered.await()
            job.cancelAndJoin()
        }
        assertEquals(listOf(unrecognized("pages", "/api/pages")), notes())
    }

    @Test
    fun `a request answered after its call ended is logged on its own`() {
        forbidden()
        val late = runBlocking { sources.call(source, "pages") { client.newCall(Request.Builder().url(site.url("/late")).build()) } }
        late.execute().close()
        assertEquals(1, notes().count { "doesn't look like a challenge" in it }, logs.list.toString())
    }

    /** A call that fails on a 429 that [send] gets where the service doesn't see the answer. */
    private fun unseen(
        operation: String,
        send: (Request) -> Response,
    ) {
        answer(429, "Retry-After" to "120")
        val status =
            assertFailsWith<StatusException> {
                runBlocking {
                    sources.call(source, operation) {
                        send(Request.Builder().url(site.url("/api/pages")).build()).use { throw HttpException(it.code) }
                    }
                }
            }
        assertEquals("RATE_LIMITED", SourceErrors.outcome(status))
        assertEquals(30, retrySeconds(status))
    }

    private fun unseenLine(operation: String) = "Source 7 $operation: failed with HTTP 429, but the answer itself wasn't seen"

    @Test
    fun `a refusal to a client of the extension's own leaves a line`() {
        val own = OkHttpClient()
        repeat(2) { unseen("pages") { own.newCall(it).execute() } }
        assertEquals(listOf(unseenLine("pages")), warnings())
    }

    @Test
    fun `a refusal to a client with the extension's own event listener leaves a line`() {
        val own = client.newBuilder().eventListener(object : EventListener() {}).build()
        unseen("search") { own.newCall(it).execute() }
        assertEquals(listOf(unseenLine("search")), warnings())
    }

    @Test
    fun `a refusal to a request on the extension's own thread leaves a line`() {
        unseen("popular") { request ->
            val response = CompletableFuture<Response>()
            thread { runCatching { client.newCall(request).execute() }.fold(response::complete, response::completeExceptionally) }
            response.get(10, TimeUnit.SECONDS)
        }
        assertEquals(listOf(unseenLine("popular")), warnings())
    }

    @Test
    fun `a challenge whose answer wasn't seen leaves a line`() {
        answer(403, "cf-mitigated" to "challenge")
        val own = client.newBuilder().eventListener(object : EventListener() {}).build()
        assertFailsWith<StatusException> {
            runBlocking { sources.call(source, "pages") { own.newCall(Request.Builder().url(site.url("/")).build()).await().close() } }
        }
        assertEquals(
            listOf("Source 7 pages: failed with a challenge (HTTP 403 or 503), but the answer itself wasn't seen"),
            warnings(),
        )
    }

    @Test
    fun `a challenge the extension reports after another answer is said to be one not passed`() {
        answer(500)
        assertFailsWith<StatusException> {
            runBlocking {
                sources.call(source, "pages") {
                    get().close()
                    throw ChallengeException("blocked")
                }
            }
        }
        assertEquals(
            listOf("Source 7 pages: GET ${site.hostName}/api/pages answered HTTP 500; a challenge that wasn't passed"),
            warnings(),
        )
    }

    @Test
    fun `a remark doesn't outlive the answer it was made on`() {
        // The same client without the part that remarks on answers.
        val plain =
            client
                .newBuilder()
                .apply { interceptors().removeIf { it.javaClass.simpleName == "CloudflareInterceptor" } }
                .build()
        answer(403)
        answer(403)
        assertFailsWith<StatusException> {
            runBlocking {
                sources.call(source, "pages") {
                    get("/first").close()
                    plain.newCall(Request.Builder().url(site.url("/second")).build()).await().use { throw HttpException(it.code) }
                }
            }
        }
        assertEquals(listOf("Source 7 pages: GET ${site.hostName}/second answered HTTP 403"), warnings())
    }

    @Test
    fun `long header values are cut and control characters in them blanked`() {
        answer(502, "Server" to "a\tb" + "c".repeat(200))
        refused()
        assertEquals(
            listOf("Source 7 pages: GET ${site.hostName}/api/pages answered HTTP 502 (Server: a b${"c".repeat(97)})"),
            warnings(),
        )
    }

    @Test
    fun `only so many repeat counts are kept`() {
        val log = RefusalLog(nanoTime = { 0L })
        val refusal = Refusal("GET", 429, "site.test", "/a", emptyList(), null)
        log.report(0, "pages", refusal)
        // Another 499 leave the first one counted, one more pushes out the oldest.
        for (id in 1L..499L) log.report(id, "pages", refusal)
        log.report(0, "pages", refusal)
        assertEquals(500, warnings().size)
        for (id in 500L..999L) log.report(id, "pages", refusal)
        log.report(0, "pages", refusal)
        assertEquals(1001, warnings().size)
    }

    @Test
    fun `a failure after an answer that was fine says nothing of an earlier refusal`() {
        answer(404)
        answer(200)
        assertFailsWith<StatusException> {
            runBlocking {
                sources.call(source, "pages") {
                    get().close()
                    get().close()
                    throw SerializationException("unexpected token")
                }
            }
        }
        assertTrue(warnings().none { "answered HTTP" in it }, warnings().toString())
    }

    @Test
    fun `a challenge without a solver is told in one line`() {
        answer(403, "cf-mitigated" to "challenge")
        val status =
            assertFailsWith<StatusException> {
                runBlocking { sources.call(source, "pages") { get().close() } }
            }
        assertEquals("CLOUDFLARE_CHALLENGE", SourceErrors.outcome(status))
        val lines = logs.list.filter { it.level.isGreaterOrEqual(Level.INFO) }.map { it.formattedMessage }
        assertEquals(1, lines.size, lines.toString())
        assertTrue("cf-mitigated: challenge); a challenge, but the network profile (none) has no solver" in lines.single(), lines.single())
    }

    @Test
    fun `a refusal that doesn't look like a challenge says so in the same line`() {
        answer(403)
        refused()
        val lines = logs.list.filter { it.level.isGreaterOrEqual(Level.INFO) }.map { it.formattedMessage }
        assertEquals(1, lines.size, lines.toString())
        assertTrue("not recognized as a challenge, solver's user agent in use: false" in lines.single(), lines.single())
    }

    @Test
    fun `repeats are counted and told with the next line`() {
        var now = 0L
        val log = RefusalLog(window = Duration.ofMinutes(5), nanoTime = { now })
        val refusal = Refusal("GET", 429, "site.test", "/a", emptyList(), null)

        repeat(4) { log.report(1, "pages", refusal) }
        // Another source, operation, host or status has a line of its own.
        log.report(2, "pages", refusal)
        log.report(1, "search", refusal)
        log.report(1, "pages", refusal.copy(host = "other.test"))
        log.report(1, "pages", refusal.copy(status = 500))
        assertEquals(5, warnings().size, warnings().toString())

        now += Duration.ofMinutes(5).toNanos()
        log.report(1, "pages", refusal.copy(path = "/b"))
        assertEquals(
            "Source 1 pages: GET site.test/b answered HTTP 429; 3 more like it since the last such line",
            warnings().last(),
        )
        now += Duration.ofMinutes(5).toNanos()
        log.report(1, "pages", refusal)
        assertEquals("Source 1 pages: GET site.test/a answered HTTP 429", warnings().last())
    }
}
