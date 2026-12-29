// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.google.rpc.ErrorInfo
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.protobuf.StatusProto
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import panelarr.mihonsource.extension.ExtensionManager
import panelarr.mihonsource.extension.ExtensionRecord
import panelarr.mihonsource.network.FileIntegrationsStore
import panelarr.mihonsource.network.LastAnswer
import panelarr.mihonsource.network.ProfileResolver
import panelarr.mihonsource.network.SolverClient
import panelarr.mihonsource.network.SourceNetworks
import panelarr.mihonsource.secret.SecretBox
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MihonSourcesTest {
    @TempDir
    lateinit var dir: Path

    private object Site : Source {
        override val id = 1L
        override val name = "Site"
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

    private fun sources(
        callTimeout: Duration = Duration.ofMinutes(2),
        webViewConfigured: Boolean = false,
        browser: BrowserState = BrowserState.Fixed(webViewConfigured),
    ): Pair<MihonSources, MihonSource> {
        val record =
            ExtensionRecord(
                pkgName = "panelarr.testext.site",
                name = "Site",
                versionName = "1",
                versionCode = 1,
                libVersion = "1.6",
                format = ExtensionRecord.Format.JAR,
                classNames = emptyList(),
                nsfw = false,
                sha256 = "",
                origin = ExtensionRecord.Origin.Upload("site.jar"),
                installedAt = "",
            )
        val extensions = ExtensionManager(dir, { _, _, _ -> emptyList() })
        return MihonSources(extensions, callTimeout = callTimeout, browser = browser) to MihonSource(Site, record)
    }

    private fun failure(
        error: Exception,
        sources: Pair<MihonSources, MihonSource> = sources(),
    ): StatusException = assertFailsWith<StatusException> { runBlocking { sources.first.call(sources.second, "test") { throw error } } }

    @Test
    fun `only answers that may differ next time, and network failures, are SOURCE_DOWN`() {
        for (code in listOf(400, 405, 418, 451, 302)) {
            val status = failure(HttpException(code))
            assertEquals("UNSUPPORTED", SourceErrors.outcome(status), "HTTP $code")
            assertEquals(Status.Code.UNIMPLEMENTED, status.status.code, "HTTP $code")
            assertEquals("the source answered HTTP $code", status.status.description)
        }
        for (code in listOf(
            408,
            425,
            500,
            503,
        )) {
            assertEquals("SOURCE_DOWN", SourceErrors.outcome(failure(HttpException(code))), "HTTP $code")
        }
        assertEquals("NOT_FOUND", SourceErrors.outcome(failure(HttpException(404))))
        assertEquals("RATE_LIMITED", SourceErrors.outcome(failure(HttpException(429))))
        assertEquals("SOURCE_DOWN", SourceErrors.outcome(failure(ConnectException("refused"))))
    }

    @Test
    fun `a stored NEEDS_WEBVIEW result is left out once a browser is configured`() {
        fun health(
            webViewConfigured: Boolean,
            reason: String,
        ): String? {
            val (sources, source) = sources(webViewConfigured = webViewConfigured)
            sources.healthOf = {
                SourceHealthService.Health(
                    ok = false,
                    reason = reason,
                    message = "stored",
                    latencyMillis = 1,
                    checkedAt = "2026-01-01T00:00:00Z",
                )
            }
            val proto = sources.toProto(source)
            return if (proto.hasHealth()) proto.health.reason else null
        }
        assertNull(health(webViewConfigured = true, reason = SourceProber.NEEDS_WEBVIEW))
        assertEquals(SourceProber.NEEDS_WEBVIEW, health(webViewConfigured = false, reason = SourceProber.NEEDS_WEBVIEW))
        assertEquals("SOURCE_DOWN", health(webViewConfigured = true, reason = "SOURCE_DOWN"))
    }

    @Test
    fun `an outage another call noted doesn't replace the site's own answer`() {
        val sources = sources()
        sources.first.webViewOutage = { _, _ -> "unreachable" }
        assertEquals("NOT_FOUND", SourceErrors.outcome(failure(HttpException(404), sources)))
        assertEquals("WEBVIEW_UNAVAILABLE", SourceErrors.outcome(failure(IOException("the page failed"), sources)))
    }

    @Test
    fun `a refused WebView explains a wrapped failure, not the site's answer or the network's`() {
        val sources = sources()
        sources.first.webViewRefusal = { _, _ -> "no WebView here" }
        val refused = failure(IOException("the extension's own words"), sources)
        assertEquals("UNSUPPORTED", SourceErrors.outcome(refused))
        assertEquals("no WebView here", refused.status.description)
        assertEquals("NOT_FOUND", SourceErrors.outcome(failure(HttpException(404), sources)))
        assertEquals("SOURCE_DOWN", SourceErrors.outcome(failure(ConnectException("refused"), sources)))
        assertEquals("SOURCE_DOWN", SourceErrors.outcome(failure(SocketTimeoutException("timeout"), sources)))
    }

    @Test
    fun `a call timeout is the network failing, also after a refused WebView`() {
        val refused = sources().apply { first.webViewRefusal = { _, _ -> "no WebView here" } }
        // What OkHttp reports for a call that ran out of time: the last cause is how it broke off.
        for (cause in listOf(IOException("Canceled"), SocketException("Socket closed"))) {
            val timeout = InterruptedIOException("timeout").apply { initCause(cause) }
            // `await` wraps it once more.
            for (error in listOf(timeout, IOException(timeout.message, timeout))) {
                for (sources in listOf(sources(), refused)) {
                    val status = failure(error, sources)
                    assertEquals("SOURCE_DOWN", SourceErrors.outcome(status), cause.toString())
                    assertEquals("the source timed out", status.status.description, cause.toString())
                }
            }
        }
        // A call cancelled for another reason didn't time out.
        assertEquals("couldn't reach the source: Canceled", failure(IOException("Canceled")).status.description)
    }

    @Test
    fun `an extension's own error thrown after the call timeout isn't the source timing out`() {
        val refused = sources().apply { first.webViewRefusal = { _, _ -> "no WebView here" } }
        // As an interceptor does that waits for a view it never gets.
        val client =
            OkHttpClient
                .Builder()
                .callTimeout(Duration.ofMillis(100))
                .addInterceptor {
                    Thread.sleep(300)
                    throw IOException("no token")
                }.build()
        val late =
            assertFailsWith<InterruptedIOException> {
                client.newCall(Request.Builder().url("http://localhost/").build()).execute()
            }
        assertEquals("no token", late.cause?.message)

        val status = failure(late, refused)

        assertEquals("UNSUPPORTED", SourceErrors.outcome(status))
        assertEquals("no WebView here", status.status.description)
        assertEquals("couldn't reach the source: no token", failure(late).status.description)
        val unsupported = InterruptedIOException("timeout").apply { initCause(UnsupportedOperationException("not here")) }
        assertEquals("UNSUPPORTED", SourceErrors.outcome(failure(unsupported)))
    }

    @Test
    fun `only a view refused with a browser says its source was unknown`() {
        fun detail(webViewConfigured: Boolean): String? {
            val sources = sources(webViewConfigured = webViewConfigured)
            val refusal = { _: Long, _: Long -> "no WebView here" }
            if (webViewConfigured) sources.first.webViewRefusal = refusal else sources.first.webViewMissing = refusal
            val refused = failure(IOException("wrapped"), sources)
            assertEquals("UNSUPPORTED", SourceErrors.outcome(refused))
            return StatusProto
                .fromThrowable(refused)!!
                .detailsList
                .single { it.`is`(ErrorInfo::class.java) }
                .unpack(ErrorInfo::class.java)
                .metadataMap[SourceErrors.DETAIL]
        }
        assertEquals(SourceErrors.WEBVIEW_SOURCE_UNKNOWN, detail(webViewConfigured = true))
        assertNull(detail(webViewConfigured = false))
    }

    /** A browser changed after every call's start, at a fixed time. */
    private class Changed(
        override val configured: Boolean,
    ) : BrowserState {
        override val changedAt: Instant = Instant.parse("2026-01-02T00:00:00Z")

        override fun changedSince(nanos: Long) = true
    }

    @Test
    fun `a call whose browser changed meanwhile can be tried again, whether it was turned on or off`() {
        val found = { _: Long, _: Long -> "noted" }
        for (configured in listOf(true, false)) {
            val outage = sources(browser = Changed(configured)).apply { first.webViewOutage = found }
            val missing = sources(browser = Changed(configured)).apply { first.webViewMissing = found }
            for (sources in listOf(outage, missing)) {
                val status = failure(IOException("the extension's own words"), sources)
                assertEquals(Status.Code.UNAVAILABLE, status.status.code)
                assertEquals("WEBVIEW_UNAVAILABLE", SourceErrors.outcome(status))
                assertContains(status.status.description.orEmpty(), "during the call; try again")
                assertEquals("NOT_FOUND", SourceErrors.outcome(failure(HttpException(404), sources)))
            }
            // Which source a view is for is as unknown with the new browser.
            val unknown = sources(browser = Changed(configured)).apply { first.webViewRefusal = found }
            assertEquals("UNSUPPORTED", SourceErrors.outcome(failure(IOException("wrapped"), unknown)))
        }
    }

    @Test
    fun `a stored WEBVIEW_UNAVAILABLE result is left out once the browser it's about is gone`() {
        fun health(
            browser: BrowserState,
            checkedAt: String,
        ): String? {
            val (sources, source) = sources(browser = browser)
            sources.healthOf = { SourceHealthService.Health(ok = false, reason = SourceErrors.WEBVIEW_UNAVAILABLE, checkedAt = checkedAt) }
            return sources
                .toProto(source)
                .takeIf { it.hasHealth() }
                ?.health
                ?.reason
        }
        val before = "2026-01-01T00:00:00Z"
        val after = "2026-01-03T00:00:00Z"
        assertNull(health(Changed(configured = true), before))
        assertNull(health(Changed(configured = false), before))
        assertEquals("WEBVIEW_UNAVAILABLE", health(Changed(configured = true), after))
        assertEquals("WEBVIEW_UNAVAILABLE", health(BrowserState.Fixed(configured = true), before))
    }

    @Test
    fun `a dropped connection stays SOURCE_DOWN after a refused WebView`() {
        val sources = sources()
        sources.first.webViewRefusal = { _, _ -> "no WebView here" }
        for (dropped in listOf(
            EOFException("\\n not found"),
            IOException("unexpected end of stream", EOFException()),
            StreamResetException(ErrorCode.REFUSED_STREAM),
            ConnectionShutdownException(),
            ProtocolException("unexpected status line"),
        )) {
            assertEquals("SOURCE_DOWN", SourceErrors.outcome(failure(dropped, sources)), dropped.toString())
        }
    }

    @Test
    fun `a refused WebView doesn't replace an answer that is already definite`() {
        val sources = sources()
        sources.first.webViewRefusal = { _, _ -> "no WebView here" }
        val missing = failure(SourceErrors.notFound("no such series"), sources)
        assertEquals("NOT_FOUND", SourceErrors.outcome(missing))
        assertEquals("no such series", missing.status.description)
        val invalid = failure(IllegalArgumentException("bad ref"), sources)
        assertEquals(Status.Code.INVALID_ARGUMENT, invalid.status.code)
        // A parse failure is what a missing WebView result turns into.
        assertEquals("UNSUPPORTED", SourceErrors.outcome(failure(NumberFormatException("empty"), sources)))
    }

    @Test
    fun `an answer that can't be read is SOURCE_DOWN, also as a cause, unless a WebView was refused`() {
        val broken = SerializationException("unexpected token in <html>")
        for (error in listOf(
            broken,
            IllegalArgumentException("bad page", broken),
            RuntimeException("failed", SerializationException("unreadable", IllegalStateException())),
        )) {
            val status = failure(error)
            assertEquals("SOURCE_DOWN", SourceErrors.outcome(status), error.toString())
            assertEquals("the source sent an answer that couldn't be read", status.status.description)
        }
        // A missing WebView result is often what couldn't be read.
        val sources = sources()
        sources.first.webViewRefusal = { _, _ -> "no WebView here" }
        assertEquals("UNSUPPORTED", SourceErrors.outcome(failure(broken, sources)))
    }

    @Test
    fun `JSON of another shape than expected is an unreadable answer, a rejected argument isn't`() {
        val refused = sources().apply { first.webViewRefusal = { _, _ -> "no WebView here" } }
        val shapes =
            listOf<() -> Unit>(
                { Json.parseToJsonElement("Forbidden").jsonObject },
                { Json.parseToJsonElement("<html></html>").jsonArray },
                { Json.parseToJsonElement("[]").jsonObject },
                { Json.parseToJsonElement("{}").jsonPrimitive },
            ).map { assertFailsWith<IllegalArgumentException> { it() } }
        for (error in shapes + RuntimeException("failed", shapes.first())) {
            val status = failure(error)
            assertEquals("SOURCE_DOWN", SourceErrors.outcome(status), error.toString())
            assertEquals("the source sent an answer that couldn't be read", status.status.description)
            assertEquals("UNSUPPORTED", SourceErrors.outcome(failure(error, refused)), error.toString())
        }
        val wrapped = SerializationException("unreadable", IllegalArgumentException("inner"))
        assertEquals("UNSUPPORTED", SourceErrors.outcome(failure(wrapped, refused)))

        // Thrown by the extension, with the JSON library only further down the stack.
        val own = assertFailsWith<IllegalArgumentException> { Json.decodeFromString(RejectingSerializer, "1") }
        for (sources in listOf(sources(), refused)) {
            assertEquals(Status.Code.INVALID_ARGUMENT, failure(own, sources).status.code)
        }
    }

    private object RejectingSerializer : KSerializer<Int> {
        override val descriptor = PrimitiveSerialDescriptor("Rejecting", PrimitiveKind.INT)

        override fun deserialize(decoder: Decoder): Int = throw IllegalArgumentException("bad key")

        override fun serialize(
            encoder: Encoder,
            value: Int,
        ) = encoder.encodeInt(value)
    }

    @Test
    fun `an unreadable answer is logged by source and exception type, without its message`() {
        val logger = LoggerFactory.getLogger(SourceErrors::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            failure(SerializationException("unexpected token in <secret answer>"))
        } finally {
            logger.detachAppender(appender)
        }
        val event = appender.list.single()
        assertEquals(
            "Source 1 sent an answer that couldn't be read (kotlinx.serialization.SerializationException)",
            event.formattedMessage,
        )
        assertNull(event.throwableProxy)
    }

    private val lenient = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Chapters(
        val chapters: List<Int>,
        val total: Int,
    )

    @Test
    fun `an unreadable answer is logged with the missing fields, their class and the kind of answer only`() {
        val logger = LoggerFactory.getLogger(SourceErrors::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val error =
            assertFailsWith<SerializationException> {
                lenient.decodeFromString<Chapters>("""{"message":"secret"}""")
            }

        fun status(
            status: Int,
            way: LastAnswer.Way,
        ) = SourceErrors.toStatus(error, 1, LastAnswer.Kind(status, "application/json", way))
        try {
            assertEquals("the source sent an answer that couldn't be read", status(200, LastAnswer.Way.DIRECT).status.description)
            // What the extension took for the answer wasn't one: say what it was.
            assertEquals("CLOUDFLARE_CHALLENGE", SourceErrors.outcome(status(200, LastAnswer.Way.SOLVER_COPY)))
            val refused = status(403, LastAnswer.Way.AFTER_SOLVING)
            assertEquals("the source refused the request (HTTP 403)", refused.status.description)
        } finally {
            logger.detachAppender(appender)
        }
        assertEquals(3, appender.list.size)
        assertEquals(
            "Source 1 sent an answer that couldn't be read (kotlinx.serialization.MissingFieldException: no chapters, total of " +
                "panelarr.mihonsource.mihon.MihonSourcesTest.Chapters; last answer: HTTP 200, application/json, the solver's copy)",
            appender.list[1].formattedMessage,
        )
        assertTrue(appender.list.none { "secret" in it.formattedMessage || it.throwableProxy != null })
    }

    @Test
    fun `an unreadable answer is explained by the last answer the call got`() {
        val (sources, source) = sources()
        val network =
            SourceNetworks(
                ProfileResolver(FileIntegrationsStore(dir), SecretBox.load(dir.resolve("secret.key"), null)),
                dir.resolve("cookies"),
                SolverClient(OkHttpClient()),
            ).forSource(source.id)
        val site = MockWebServer()
        site.enqueue(
            MockResponse
                .Builder()
                .code(403)
                .body("no")
                .build(),
        )
        site.start()
        site.use {
            val status =
                assertFailsWith<StatusException> {
                    runBlocking {
                        sources.call(source, "test") {
                            network.client
                                .newCall(Request.Builder().url(site.url("/")).build())
                                .await()
                                .close()
                            throw SerializationException("unexpected token")
                        }
                    }
                }
            assertEquals("the source refused the request (HTTP 403)", status.status.description)
        }
    }

    @Test
    fun `waiting for a title counts towards the call's time limit, and isn't the source failing`() {
        val (sources, source) = sources(Duration.ofMillis(200))
        // Noted by another call: this one never got to the source.
        sources.webViewOutage = { _, _ -> "down" }
        sources.webViewRefusal = { _, _ -> "no WebView here" }
        runBlocking {
            sources.titleCalls.withLock(source.id to "a") {
                val manga = Mapping.mangaFor("a")
                // Site's getMangaUpdate isn't implemented: reaching it would fail differently.
                val status = assertFailsWith<StatusException> { sources.mangaUpdate(source, "test", manga) }
                assertEquals(Status.Code.ABORTED, status.status.code)
                assertEquals("another call for this title is still running", status.status.description)
            }
        }
        assertEquals(0, sources.titleCalls.size)
    }

    @Test
    fun `a source too slow with a title it was asked for is still SOURCE_DOWN`() {
        val (sources, source) = sources(Duration.ofMillis(200))
        val slow =
            object : Source by Site {
                override suspend fun getMangaUpdate(
                    manga: SManga,
                    chapters: List<SChapter>,
                    fetchDetails: Boolean,
                    fetchChapters: Boolean,
                ): SMangaUpdate {
                    delay(10_000)
                    error("not reached")
                }
            }
        val status =
            assertFailsWith<StatusException> {
                runBlocking { sources.mangaUpdate(MihonSource(slow, source.extension), "test", Mapping.mangaFor("a")) }
            }
        assertEquals("SOURCE_DOWN", SourceErrors.outcome(status))
    }

    @Test
    fun `a check doesn't count a wait for a title as a failure`() {
        val (sources, source) = sources(Duration.ofMillis(200))
        val listed =
            object : Source by Site {
                override suspend fun getPopularManga(page: Int) = MangasPage(listOf(Mapping.mangaFor("a").apply { title = "A" }), false)
            }
        val result =
            runBlocking {
                sources.titleCalls.withLock(source.id to "a") {
                    SourceProber(sources).probe(MihonSource(listed, source.extension), setOf(CheckStepKind.DETAILS))
                }
            }
        val details = result.steps.single { it.step == CheckStepKind.DETAILS }
        assertTrue(details.skipped, details.toString())
        assertEquals("another call for this title is still running", details.message)
        assertTrue(result.ok, result.steps.toString())
    }

    @Test
    fun `after a refused WebView, only the call running out of time is SOURCE_DOWN`() {
        val sources = sources(Duration.ofMillis(200))
        sources.first.webViewRefusal = { _, _ -> "no WebView here" }

        fun outcome(block: suspend () -> Unit) =
            SourceErrors.outcome(
                assertFailsWith<StatusException> { runBlocking { sources.first.call(sources.second, "test") { block() } } },
            )
        assertEquals("SOURCE_DOWN", outcome { delay(10_000) })
        // The extension's own limits on its wait for the view.
        assertEquals("UNSUPPORTED", outcome { throw TimeoutException("no view") })
        assertEquals("UNSUPPORTED", outcome { withTimeout(1) { delay(10_000) } })
    }
}
