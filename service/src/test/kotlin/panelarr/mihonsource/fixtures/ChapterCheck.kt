// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.fixtures

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import panelarr.source.v1.Source
import panelarr.source.v1.SourcePluginServiceGrpcKt.SourcePluginServiceCoroutineStub
import panelarr.source.v1.listChaptersRequest

/** Asks for the chapters of many series past the cache, a few at once, as a host's scheduled check does. */
class ChapterCheck(
    private val api: SourcePluginServiceCoroutineStub,
    private val sources: List<Source>,
) {
    /** Spreads [series] over the sources; [seen] gets each one's number of chapters. */
    suspend fun run(
        series: List<String>,
        seen: (series: String, chapters: Int) -> Unit = { _, _ -> },
    ) = coroutineScope {
        val turns = Semaphore(AT_ONCE)
        series
            .mapIndexed { index, name -> async { turns.withPermit { seen(name, chapters(sources[index % sources.size], name)) } } }
            .awaitAll()
    }

    private suspend fun chapters(
        source: Source,
        series: String,
    ): Int =
        api
            .listChapters(
                listChaptersRequest {
                    sourceId = source.id
                    // The lib 1.4 test extension's keys are paths.
                    seriesKey = if ("14" in source.name) "/html/series/$series" else series
                    refresh = true
                },
            ).chaptersCount

    private companion object {
        const val AT_ONCE = 7
    }
}
