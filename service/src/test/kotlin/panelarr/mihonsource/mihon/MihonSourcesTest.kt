// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.extension.ExtensionManager
import panelarr.mihonsource.extension.ExtensionRecord
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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

    private fun sources(callTimeout: Duration = Duration.ofMinutes(2)): Pair<MihonSources, MihonSource> {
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
        return MihonSources(extensions, callTimeout = callTimeout) to MihonSource(Site, record)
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
