// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import io.grpc.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import panelarr.source.v1.PopularRequest
import panelarr.source.v1.PopularResponse
import panelarr.source.v1.popularRequest
import panelarr.source.v1.popularResponse
import panelarr.source.v1.series
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class ResultCacheTest {
    private var clock = 0L
    private val loads = AtomicInteger()

    private fun cache(maxBytes: Long = 1_000_000) = ResultCache(mapOf(ResultCache.Kind.LIST to Duration.ofMinutes(5)), maxBytes) { clock }

    private fun request(page: Int): PopularRequest =
        popularRequest {
            sourceId = "1"
            this.page = page
        }

    private suspend fun ResultCache.popular(
        page: Int,
        sourceId: Long = 1,
    ): PopularResponse =
        get(sourceId, "popular", ResultCache.Kind.LIST, request(page)) {
            loads.incrementAndGet()
            popularResponse { series += series { key = "s$page" } }
        }

    @Test
    fun `results are reused until they expire`() =
        runBlocking {
            val cache = cache()
            cache.popular(1)
            cache.popular(1)
            assertEquals(1, loads.get())
            cache.popular(2)
            assertEquals(2, loads.get())
            clock += Duration.ofMinutes(6).toNanos()
            cache.popular(1)
            assertEquals(3, loads.get())
        }

    @Test
    fun `concurrent identical calls share one load`() =
        runBlocking {
            val cache = cache()
            val results =
                (1..5)
                    .map {
                        async {
                            cache.get(1, "popular", ResultCache.Kind.LIST, request(1)) {
                                loads.incrementAndGet()
                                delay(100)
                                popularResponse { series += series { key = "slow" } }
                            }
                        }
                    }.awaitAll()
            assertEquals(1, loads.get())
            assertEquals(5, results.count { it.seriesList.single().key == "slow" })
        }

    @Test
    fun `a cancelled load doesn't cancel the calls that joined it`() =
        runBlocking {
            val cache = cache()
            val never = CompletableDeferred<Unit>()
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    cache.get(1, "popular", ResultCache.Kind.LIST, request(1)) {
                        never.await()
                        popularResponse {}
                    }
                }
            val joined = (1..2).map { async(start = CoroutineStart.UNDISPATCHED) { cache.popular(1) } }
            first.cancelAndJoin()
            assertEquals(
                listOf("s1", "s1"),
                joined.awaitAll().map { it.seriesList.single().key },
            )
            assertEquals(1, loads.get())
        }

    @Test
    fun `a caller that takes over never finds the cancelled load again`() =
        runBlocking(Dispatchers.Default) {
            val cache = cache()
            val started = CompletableDeferred<Unit>()
            val first =
                async {
                    cache.get(1, "popular", ResultCache.Kind.LIST, request(1)) {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                }
            started.await()
            // Unconfined: it takes over inside the first caller's completion of the shared load,
            // before anything that comes after it there.
            val joined = async(Dispatchers.Unconfined) { cache.popular(1) }

            first.cancel()

            assertEquals("s1", withTimeout(5_000) { joined.await() }.seriesList.single().key)
        }

    @Test
    fun `a load that cancels itself fails for all who joined it`() =
        runBlocking {
            val cache = cache()
            val fail = CompletableDeferred<Unit>()
            val callers =
                (1..5).map {
                    async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching {
                            cache.get<PopularResponse>(1, "popular", ResultCache.Kind.LIST, request(1)) {
                                loads.incrementAndGet()
                                fail.await()
                                throw CancellationException("the extension's own")
                            }
                        }.exceptionOrNull()
                    }
                }
            fail.complete(Unit)

            callers.awaitAll().forEach { assertEquals("the extension's own", assertIs<CancellationException>(it).message) }
            assertEquals(1, loads.get())
        }

    @Test
    fun `errors aren't cached, bypass refreshes, invalidation drops a source`() =
        runBlocking {
            val cache = cache()
            assertFailsWith<IllegalStateException> {
                cache.get(1, "popular", ResultCache.Kind.LIST, request(1)) { error("boom") }
            }
            cache.popular(1)
            assertEquals(1, loads.get())

            val bypass = Context.current().withValue(ResultCache.BYPASS, true)
            val previous = bypass.attach()
            try {
                cache.popular(1)
            } finally {
                bypass.detach(previous)
            }
            assertEquals(2, loads.get())

            cache.popular(1, sourceId = 2)
            cache.invalidate(1)
            cache.popular(1)
            cache.popular(1, sourceId = 2)
            assertEquals(4, loads.get())
        }

    @Test
    fun `size is bounded`() =
        runBlocking {
            val cache = cache(maxBytes = 100)
            (1..20).forEach { cache.popular(it) }
            cache.popular(1)
            assertEquals(21, loads.get())
        }

    @Test
    fun `kinds without a lifetime aren't cached`() =
        runBlocking {
            val cache = cache()
            repeat(2) {
                cache.get(1, "pages", ResultCache.Kind.PAGES, request(1)) {
                    loads.incrementAndGet()
                    popularResponse {}
                }
            }
            assertEquals(2, loads.get())
        }
}
