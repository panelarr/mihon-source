// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.it

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.api.SourcePluginApi
import panelarr.mihonsource.fixtures.FakeSite
import panelarr.mihonsource.fixtures.TestExtensions
import panelarr.mihonsource.mihon.MihonSources
import panelarr.mihonsource.network.FileIntegrationsStore
import panelarr.mihonsource.network.PushedProfiles
import panelarr.mihonsource.secret.SecretBox
import panelarr.source.v1.getSeriesRequest
import panelarr.source.v1.listChaptersRequest
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Calls for one title at once, against a test extension that refuses to work on a title twice. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TitleCallsTest {
    private lateinit var site: FakeSite
    private lateinit var service: TestService
    private lateinit var sources: MihonSources
    private lateinit var api: SourcePluginApi
    private lateinit var en: String

    private var release = CountDownLatch(0)

    @BeforeAll
    fun start(
        @TempDir dir: Path,
    ) {
        site = FakeSite()
        System.setProperty("panelarr.testext.baseUrl", site.baseUrl)
        service = TestService(dir.resolve("data"))
        service.install(TestExtensions.lib16)
        // The API over the service's own extensions, to see which calls are waiting.
        sources = MihonSources(service.app.extensions)
        val store = FileIntegrationsStore(dir.resolve("integrations"))
        api = SourcePluginApi(sources, PushedProfiles(store, SecretBox.load(dir.resolve("secret.key"), null)))
        en =
            sources
                .all()
                .single { it.name == "Lib16 Test" && it.lang == "en" }
                .id
                .toString()
    }

    @AfterEach
    fun letGo() {
        release.countDown()
        site.override = { null }
    }

    @AfterAll
    fun stop() {
        service.close()
        site.close()
        System.clearProperty("panelarr.testext.baseUrl")
    }

    /** Holds the site's answer for the details of [key], and returns once the request is there. */
    private fun holdDetails(key: String): CountDownLatch {
        release = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        val held = release
        site.override = { request ->
            if (request.url.encodedPath == "/api/series/$key") {
                arrived.countDown()
                held.await(LIMIT_SECONDS, TimeUnit.SECONDS)
            }
            null
        }
        return arrived
    }

    private suspend fun series(key: String) =
        api.getSeries(
            getSeriesRequest {
                sourceId = en
                this.key = key
            },
        )

    private suspend fun chapters(key: String) =
        api.listChapters(
            listChaptersRequest {
                sourceId = en
                seriesKey = key
            },
        )

    /** Until [call] waits for its title, or has ended without waiting. */
    private suspend fun queued(
        call: Deferred<*>,
        key: String,
    ) {
        while (!call.isCompleted && sources.titleCalls.waiting(en.toLong() to key) == 0) delay(1)
    }

    @Test
    fun `calls for one title run one after another, other titles side by side`() =
        runBlocking {
            val arrived = holdDetails("one")
            withTimeout(LIMIT_SECONDS * 1000) {
                val details = async(Dispatchers.Default) { series("one") }
                assertTrue(arrived.await(LIMIT_SECONDS, TimeUnit.SECONDS))
                val list = async(Dispatchers.Default) { runCatching { chapters("one") } }
                queued(list, "one")
                assertEquals("Series two", series("two").series.title)
                assertEquals(2, chapters("two").chaptersCount)
                release.countDown()
                assertEquals("Series one", details.await().series.title)
                assertEquals(2, list.await().getOrThrow().chaptersCount)
            }
            assertEquals(0, sources.titleCalls.size)
        }

    @Test
    fun `a cancelled call lets the next one for its title through`() =
        runBlocking {
            val arrived = holdDetails("three")
            withTimeout(LIMIT_SECONDS * 1000) {
                val details = async(Dispatchers.Default) { series("three") }
                assertTrue(arrived.await(LIMIT_SECONDS, TimeUnit.SECONDS))
                val list = async(Dispatchers.Default) { runCatching { chapters("three") } }
                queued(list, "three")
                details.cancelAndJoin()
                // The site still holds the cancelled request.
                assertEquals(2, list.await().getOrThrow().chaptersCount)
            }
            assertEquals(0, sources.titleCalls.size)
        }

    private companion object {
        const val LIMIT_SECONDS = 30L
    }
}
