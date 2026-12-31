// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.it

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.config.AppConfig
import panelarr.mihonsource.fixtures.ChapterCheck
import panelarr.mihonsource.fixtures.FakeSite
import panelarr.mihonsource.fixtures.TestExtensions
import panelarr.source.v1.listSourcesRequest
import java.lang.management.ManagementFactory
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Big chapter checks leave nothing behind: what is in use after a full collection, the threads
 * and the classes stay level however many run. Series are new each time, so whatever is kept
 * per series shows too. What the JVM itself holds on to is `:service:memoryCheck`'s part.
 */
class MemoryGrowthTest {
    @TempDir
    lateinit var dir: Path

    private class Kept(
        val heapKb: Long,
        val threads: Int,
        val classes: Int,
    )

    @Test
    fun `repeated checks of many series keep nothing`() {
        FakeSite().use { site ->
            System.setProperty("panelarr.testext.baseUrl", site.baseUrl)
            try {
                val config = TestService(dir.resolve("data"), cacheTtls = AppConfig.DEFAULT_CACHE_TTLS, cacheMaxBytes = CACHE_BYTES)
                config.use { service -> levelsOff(service, site) }
            } finally {
                System.clearProperty("panelarr.testext.baseUrl")
            }
        }
    }

    private fun levelsOff(
        service: TestService,
        site: FakeSite,
    ) = runBlocking {
        service.install(TestExtensions.lib14)
        service.install(TestExtensions.lib16)
        val check = ChapterCheck(service.sources, service.sources.listSources(listSourcesRequest { }).sourcesList)
        var next = 0

        suspend fun checks(times: Int): Kept {
            repeat(times) {
                check.run(List(SERIES) { "title-${next++}" })
                site.forget()
            }
            return kept()
        }
        val before = checks(WARM_UP)
        val after = checks(CHECKS)
        val grown = after.heapKb - before.heapKb
        assertTrue(grown < MAX_GROWTH_KB, "$CHECKS checks of $SERIES series left $grown KB behind")
        assertTrue(after.threads - before.threads < MAX_MORE_THREADS, "threads: ${before.threads}, then ${after.threads}")
        assertTrue(after.classes - before.classes < MAX_MORE_CLASSES, "classes: ${before.classes}, then ${after.classes}")
    }

    private fun kept(): Kept {
        val memory = ManagementFactory.getMemoryMXBean()
        // Several, as weakly held things and what they hold go one after another.
        repeat(COLLECTIONS) { System.gc() }
        return Kept(
            memory.heapMemoryUsage.used / BYTES_PER_KB,
            ManagementFactory.getThreadMXBean().threadCount,
            ManagementFactory.getClassLoadingMXBean().loadedClassCount,
        )
    }

    private companion object {
        const val SERIES = 1000
        const val WARM_UP = 10
        const val CHECKS = 10
        const val CACHE_BYTES = 1024L * 1024
        const val COLLECTIONS = 3
        const val BYTES_PER_KB = 1024

        /** About 70 bytes for each of the 10,000 calls. Warm by then, they leave about 250 KB. */
        const val MAX_GROWTH_KB = 700L
        const val MAX_MORE_THREADS = 20
        const val MAX_MORE_CLASSES = 200
    }
}
