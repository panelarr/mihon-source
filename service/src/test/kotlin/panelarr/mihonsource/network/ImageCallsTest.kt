// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.compat.ImageJob
import panelarr.mihonsource.compat.ImageMemory
import panelarr.mihonsource.compat.ImageWork
import panelarr.mihonsource.mihon.SourceErrors
import panelarr.mihonsource.secret.SecretBox
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Requests whose answers an extension's interceptor works on as pictures. */
class ImageCallsTest {
    @TempDir
    lateinit var dir: Path

    private val executor = Executors.newCachedThreadPool()
    private val before = ImageWork.memory

    /** Room for one [PAGE_SIDE] page. */
    private val memory = ImageMemory(atOnce = PAGE_BYTES + MB, largest = 2 * PAGE_BYTES + MB, patience = Duration.ofMinutes(5))
    private val letGo = CountDownLatch(1)

    private val site =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.url.encodedPath
                        val answer = MockResponse.Builder()
                        if (path == "/slow") answer.headersDelay(LIMIT_MILLIS * 3, TimeUnit.MILLISECONDS)
                        return answer
                            .body(
                                Buffer().write(
                                    when {
                                        "huge" in path -> picture(HUGE_SIDE)
                                        "damaged" in path -> picture(SMALL_SIDE).copyOf(PNG_HEADER_BYTES)
                                        "page" in path -> picture(PAGE_SIDE)
                                        else -> byteArrayOf(1)
                                    },
                                ),
                            ).build()
                    }
                }
            start()
        }

    @BeforeEach
    fun useSmallMemory() {
        ImageWork.memory = memory
    }

    @AfterEach
    fun close() {
        letGo.countDown()
        executor.shutdownNow()
        ImageWork.memory = before
        site.close()
    }

    private fun picture(side: Int): ByteArray =
        ByteArrayOutputStream()
            .also { ImageIO.write(BufferedImage(side, side, BufferedImage.TYPE_BYTE_BINARY), "png", it) }
            .toByteArray()

    private fun client(profile: ProfileSettings = ProfileSettings(id = "p", name = "P")): OkHttpClient {
        val store = FileIntegrationsStore(dir)
        store.putProfile(profile)
        store.assign(1, profile.id)
        val networks =
            SourceNetworks(
                ProfileResolver(store, SecretBox.load(dir.resolve("secret.key"), null)),
                dir.resolve("cookies"),
                SolverClient(OkHttpClient()),
            )
        return networks
            .forSource(1)
            .client
            .newBuilder()
            .addInterceptor { chain -> rebuilt(chain.proceed(chain.request())) }
            .build()
    }

    /** What extensions do with cut-up pages, more or less carefully. */
    private fun rebuilt(response: Response): Response {
        val path = response.request.url.encodedPath
        if ("page" !in path) return response
        val bytes = response.body.bytes()
        val decoded =
            if ("careless" in path) {
                runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                    ?: return response.newBuilder().body(okhttp3.ResponseBody.EMPTY).build()
            } else {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        val page = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
        if ("slow" in path) Thread.sleep(LIMIT_MILLIS * 3)
        check("broken" !in path) { "the extension failed" }
        val out = Buffer()
        page.compress(Bitmap.CompressFormat.PNG, 100, out.outputStream())
        return response.newBuilder().body(out.readByteArray().toResponseBody()).build()
    }

    private fun OkHttpClient.call(path: String): Call = newCall(Request.Builder().url(site.url(path)).build())

    private fun Call.start(): Future<Int> = executor.submit<Int> { execute().use { it.body.bytes().size } }

    private fun Future<Int>.size(): Int = get(WAIT_SECONDS, TimeUnit.SECONDS)

    private fun Future<*>.failure(): Throwable =
        assertFailsWith<ExecutionException> { get(WAIT_SECONDS, TimeUnit.SECONDS) }.cause.let { assertIs<IOException>(it) }

    /** Another source's page, which takes all memory until [letGo]. */
    private fun holdMemory(): Future<*> {
        val holding = CountDownLatch(1)
        val holder =
            executor.submit {
                ImageWork(ImageJob("other")).run {
                    ImageWork.decoding(PAGE_SIDE, PAGE_SIDE, 0, 0)
                    holding.countDown()
                    letGo.await()
                }
            }
        assertTrue(holding.await(WAIT_SECONDS, TimeUnit.SECONDS))
        return holder
    }

    private fun awaitLine(count: Int) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (memory.inLine != count) {
            check(System.nanoTime() < end) { "${memory.inLine} in line, not $count" }
            Thread.sleep(1)
        }
    }

    @Test
    fun `many pages at once take turns and all arrive`() {
        val client = client()

        val pages = (1..8).map { client.call("/page/$it").start() }

        pages.forEach { assertTrue(it.size() > 0) }
        assertEquals(0, memory.inUse)
        assertEquals(0, memory.inLine)
    }

    @Test
    fun `waiting for memory counts neither as the site's time nor as its place`() {
        val holder = holdMemory()
        val client = client(ProfileSettings(id = "p", name = "P", concurrency = 1, callTimeoutMillis = LIMIT_MILLIS))
        val page = client.call("/page/1").start()
        awaitLine(1)

        // The only place at the site is free again, and other answers don't need memory.
        assertEquals(1, client.call("/plain").start().size())
        Thread.sleep(LIMIT_MILLIS * 2)
        letGo.countDown()
        holder.get(WAIT_SECONDS, TimeUnit.SECONDS)

        assertTrue(page.size() > 0)
        assertEquals(0, memory.inUse)
        // The limit still holds for the site.
        assertEquals(
            "timeout",
            client
                .call("/slow")
                .start()
                .failure()
                .message,
        )
    }

    @Test
    fun `the time limit goes on after waiting`() {
        val holder = holdMemory()
        val client = client(ProfileSettings(id = "p", name = "P", callTimeoutMillis = LIMIT_MILLIS))
        val page = client.call("/page/slow").start()
        awaitLine(1)
        letGo.countDown()
        holder.get(WAIT_SECONDS, TimeUnit.SECONDS)

        assertEquals("timeout", page.failure().message)
        assertEquals(0, memory.inUse)
    }

    @Test
    fun `a cancelled page stops waiting`() {
        val holder = holdMemory()
        val call = client().call("/page/1")
        val page = call.start()
        awaitLine(1)

        call.cancel()

        assertEquals("Canceled", page.failure().message)
        assertEquals(0, memory.inLine)
        letGo.countDown()
        holder.get(WAIT_SECONDS, TimeUnit.SECONDS)
        assertEquals(0, memory.inUse)
    }

    @Test
    fun `a page too large is refused, whatever the extension makes of it`() {
        val client = client()

        listOf("/huge-page", "/careless/huge-page").forEach { path ->
            val status = SourceErrors.toStatus(client.call(path).start().failure(), 1)

            assertEquals("UNSUPPORTED", SourceErrors.outcome(status))
            assertTrue("too large for the service's memory" in status.status.description.orEmpty(), status.message)
        }
        assertEquals(0, memory.inUse)
    }

    @Test
    fun `a damaged page says so`() {
        val status = SourceErrors.toStatus(client().call("/damaged-page").start().failure(), 1)

        assertEquals("SOURCE_DOWN", SourceErrors.outcome(status))
        assertEquals("the source sent a picture that couldn't be read", status.status.description)
        assertEquals(0, memory.inUse)
    }

    @Test
    fun `an extension's failure gives the memory back`() {
        assertEquals(
            "the extension failed",
            client()
                .call("/broken-page")
                .start()
                .failure()
                .cause
                ?.message,
        )

        assertEquals(0, memory.inUse)
    }

    @Test
    fun `asynchronous requests made during a call share its memory`() {
        val client = client()
        val job = ImageJob(1L)
        val answer = CompletableFuture<Int>()

        ImageWork(job).run {
            ImageWork.decoding(PAGE_SIDE, PAGE_SIDE, 0, 0)
            client.call("/page/1").enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        answer.completeExceptionally(e)
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        answer.complete(response.use { it.body.bytes().size })
                    }
                },
            )
            // On its own it would wait for what this call holds.
            assertTrue(answer.get(WAIT_SECONDS, TimeUnit.SECONDS) > 0)
        }
        assertEquals(0, memory.inUse)
    }

    private companion object {
        const val MB = 1024L * 1024
        const val PAGE_SIDE = 1200
        const val PAGE_BYTES = 3L * 4 * PAGE_SIDE * PAGE_SIDE
        const val SMALL_SIDE = 40

        /** The signature and the first chunk, with the size and no pixels. */
        const val PNG_HEADER_BYTES = 33
        const val HUGE_SIDE = 8000
        const val LIMIT_MILLIS = 500L
        const val WAIT_SECONDS = 20L
    }
}
