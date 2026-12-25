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
import io.grpc.StatusException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.extension.ExtensionManager
import panelarr.mihonsource.extension.ExtensionRecord
import java.io.IOException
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

    @Test
    fun `an outage another call noted doesn't replace the site's own answer`() {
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
        val sources = MihonSources(ExtensionManager(dir, { _, _, _ -> emptyList() }))
        sources.webViewOutage = { _, _ -> "unreachable" }

        fun outcome(error: Exception): String =
            SourceErrors.outcome(
                assertFailsWith<StatusException> { runBlocking { sources.call(MihonSource(Site, record), "test") { throw error } } },
            )
        assertEquals("NOT_FOUND", outcome(HttpException(404)))
        assertEquals("WEBVIEW_UNAVAILABLE", outcome(IOException("the page failed")))
    }
}
