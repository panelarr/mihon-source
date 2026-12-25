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
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.extension.ExtensionManager
import panelarr.mihonsource.extension.ExtensionRecord
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.nio.file.Path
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

    private fun sources(): Pair<MihonSources, MihonSource> {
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
        return MihonSources(ExtensionManager(dir, { _, _, _ -> emptyList() })) to MihonSource(Site, record)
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
}
