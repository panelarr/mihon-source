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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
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
        answer(403)
        answer(200)
        runBlocking {
            sources.call(source, "pages") {
                get().close()
                get().close()
                get().close()
            }
        }
        assertEquals(emptyList(), warnings())
        assertTrue(logs.list.none { it.level == Level.INFO && "403" in it.formattedMessage }, logs.list.toString())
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
