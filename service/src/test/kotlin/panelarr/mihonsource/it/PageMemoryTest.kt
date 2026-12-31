// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.it

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.compat.ImageJob
import panelarr.mihonsource.compat.ImageMemory
import panelarr.mihonsource.compat.ImageWork
import panelarr.mihonsource.fixtures.FakeSite
import panelarr.mihonsource.fixtures.TestExtensions
import panelarr.source.v1.fetchImageRequest
import panelarr.source.v1.listSourcesRequest
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Pages a test extension puts back together, with memory for one at a time. */
class PageMemoryTest {
    private val memory = ImageMemory(atOnce = PAGE_BYTES * 3 / 2, largest = PAGE_BYTES * 2)
    private val before = ImageWork.memory
    private lateinit var site: FakeSite
    private lateinit var service: TestService
    private lateinit var source: String

    @BeforeEach
    fun start(
        @TempDir dir: Path,
    ) {
        site = FakeSite()
        System.setProperty("panelarr.testext.baseUrl", site.baseUrl)
        service = TestService(dir.resolve("data"))
        service.install(TestExtensions.lib16)
        ImageWork.memory = memory
        val image = BufferedImage(SIDE, SIDE, BufferedImage.TYPE_INT_RGB)
        val page = ByteArrayOutputStream().also { ImageIO.write(image, "jpeg", it) }.toByteArray()
        site.override = { request ->
            if (request.url.encodedPath.startsWith("/scrambled/")) MockResponse.Builder().body(Buffer().write(page)).build() else null
        }
        source =
            runBlocking {
                service.sources
                    .listSources(listSourcesRequest { })
                    .sourcesList
                    .first { it.name == "Lib16 Test" }
                    .id
            }
    }

    @AfterEach
    fun stop() {
        ImageWork.memory = before
        service.close()
        site.close()
        System.clearProperty("panelarr.testext.baseUrl")
    }

    private suspend fun fetch(path: String): Int =
        service.sources
            .fetchImage(
                fetchImageRequest {
                    sourceId = source
                    ref = "${site.baseUrl}$path"
                },
            ).toList()
            .sumOf { it.chunk.size() }

    private suspend fun until(condition: () -> Boolean) = withTimeout(WAIT_MILLIS) { while (!condition()) delay(1) }

    @Test
    fun `pages opened at once all arrive`() =
        runBlocking {
            val pages = (1..12).map { async(Dispatchers.IO) { fetch("/scrambled/$it") } }

            assertTrue(pages.awaitAll().all { it > 0 })
            until { memory.inUse == 0L }
            assertEquals(0, memory.inLine)
        }

    @Test
    fun `a caller that leaves frees its place in line, and other pages don't wait`() =
        runBlocking {
            val letGo = CompletableDeferred<Unit>()
            val job = ImageJob("other").apply { begin() }
            val holder =
                async(Dispatchers.IO + ImageWork(job).element()) {
                    ImageWork.decoding(SIDE, SIDE, 0, 0)
                    letGo.await()
                    job.end()
                }
            until { memory.inUse > 0 }
            val leaving = async(Dispatchers.IO) { fetch("/scrambled/1") }
            until { memory.inLine == 1 }

            assertTrue(fetch("/images/plain.png") > 0)
            assertEquals(1, memory.inLine)
            leaving.cancelAndJoin()

            until { memory.inLine == 0 }
            letGo.complete(Unit)
            holder.await()
            assertEquals(0, memory.inUse)
        }

    private companion object {
        const val SIDE = 1200
        const val PAGE_BYTES = 3L * 4 * SIDE * SIDE
        const val WAIT_MILLIS = 20_000L
    }
}
