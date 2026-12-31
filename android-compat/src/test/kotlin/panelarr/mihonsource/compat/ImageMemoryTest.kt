// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.compat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Who gets memory for pictures, and that it always comes back. */
class ImageMemoryTest {
    private val executor = Executors.newCachedThreadPool()
    private val releases = mutableListOf<CountDownLatch>()

    /** Room for three pages of [PAGE] at once. */
    private val memory = ImageMemory(atOnce = 3 * PAGE_BYTES, largest = 5 * PAGE_BYTES, patience = Duration.ofMinutes(5))

    @AfterEach
    fun close() {
        releases.forEach { it.countDown() }
        executor.shutdownNow()
    }

    /** A request that works on a page of [pixels] and then holds on until [finish]. */
    private inner class Page(
        source: String,
        pixels: Int = PAGE,
        private val memory: ImageMemory = this@ImageMemoryTest.memory,
        val job: ImageJob = ImageJob(source, memory),
        /** More pixels wanted once [grow] is called. */
        more: Int = 0,
    ) {
        val gone = AtomicBoolean()
        private val working = CountDownLatch(1)
        private val finish = CountDownLatch(1).also { releases += it }
        private val growing = CountDownLatch(1).also { releases += it }
        private val grown = CountDownLatch(1)
        private val line = memory.inLine
        private val result: Future<*> =
            executor.submit {
                ImageWork(job, gone::get).run {
                    ImageWork.creating(1, 1)
                    ImageWork.decoding(pixels, 1, 0, 0)
                    working.countDown()
                    if (more > 0) {
                        growing.await()
                        ImageWork.decoding(more, 1, 0, 0)
                        grown.countDown()
                    }
                    finish.await()
                }
            }

        fun works() = apply { assertTrue(working.await(WAIT_SECONDS, TimeUnit.SECONDS)) }

        fun waits() =
            apply {
                until { memory.inLine > line }
                assertEquals(1, working.count)
            }

        fun grow() = growing.countDown()

        fun hasGrown() = assertTrue(grown.await(WAIT_SECONDS, TimeUnit.SECONDS))

        fun end() {
            finish.countDown()
            result.get(WAIT_SECONDS, TimeUnit.SECONDS)
        }

        fun refusal(): ImageException.Kind =
            assertIs<ImageException>(assertFailsWith<ExecutionException> { result.get(WAIT_SECONDS, TimeUnit.SECONDS) }.cause).kind

        fun waitsStill(): Boolean = working.count == 1L
    }

    private fun until(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!condition()) {
            check(System.nanoTime() < end) { "it never happened" }
            Thread.sleep(1)
        }
    }

    @Test
    fun `a page waits while others hold the memory and goes on when one ends`() {
        val first = Page("a").works()
        val second = Page("b").works()
        val third = Page("c").works()
        val fourth = Page("d").waits()
        assertEquals(3 * PAGE_BYTES, memory.inUse)

        second.end()

        fourth.works()
        listOf(first, third, fourth).forEach { it.end() }
        assertEquals(0, memory.inUse)
        assertEquals(0, memory.inLine)
    }

    @Test
    fun `a page that is gone leaves the line without anything`() {
        val holders = listOf("a", "b", "c").map { Page(it).works() }
        val leaving = Page("d").waits()

        leaving.gone.set(true)

        assertEquals(ImageException.Kind.CANCELLED, leaving.refusal())
        assertEquals(0, memory.inLine)
        holders.forEach { it.end() }
        assertEquals(0, memory.inUse)
    }

    @Test
    fun `waiting has a limit`() {
        val short = ImageMemory(atOnce = PAGE_BYTES, largest = PAGE_BYTES, patience = Duration.ofMillis(100))
        val holder = Page("a", memory = short).works()

        assertEquals(ImageException.Kind.BUSY, Page("b", memory = short).refusal())

        holder.end()
        assertEquals(0, short.inUse)
    }

    @Test
    fun `a source alone gets all, and others take turns with it`() {
        val holders = List(3) { Page("a").works() }
        val fourth = Page("a").waits()
        val other = Page("b").waits()
        val another = Page("b").waits()

        holders[0].end()
        // It came last to the line, but its source has had nothing yet.
        other.works()
        assertTrue(fourth.waitsStill())
        holders[1].end()
        fourth.works()
        assertTrue(another.waitsStill())
        holders[2].end()

        another.works()
        listOf(fourth, other, another).forEach { it.end() }
        assertEquals(0, memory.inUse)
    }

    @Test
    fun `a source whose pages take long doesn't hold up another one`() {
        val quick = ImageMemory(3 * PAGE_BYTES, 4 * PAGE_BYTES, patience = Duration.ofMinutes(5), slow = Duration.ofMillis(50))
        val holders = List(3) { Page("a", memory = quick).works() }

        val own = Page("a", memory = quick).waits()
        val other = Page("b", memory = quick).works()
        val third = Page("c", memory = quick).waits()

        assertTrue(own.waitsStill())
        assertEquals(4 * PAGE_BYTES, quick.inUse)
        (holders + other).forEach { it.end() }
        listOf(own, third).forEach { it.works().end() }
        assertEquals(0, quick.inUse)
    }

    @Test
    fun `another source keeps getting in while a slow one has a page in line`() {
        val quick = ImageMemory(2 * PAGE_BYTES, 3 * PAGE_BYTES, patience = Duration.ofMinutes(5), slow = Duration.ofMillis(50))
        val holders = List(2) { Page("a", memory = quick).works() }
        val own = Page("a", memory = quick).waits()

        repeat(3) { Page("b", memory = quick).works().end() }

        assertTrue(own.waitsStill())
        holders.forEach { it.end() }
        own.works().end()
        assertEquals(0, quick.inUse)
    }

    @Test
    fun `a slow source's page in line goes first once it fits`() {
        val quick = ImageMemory(2 * PAGE_BYTES, 3 * PAGE_BYTES, patience = Duration.ofMinutes(5), slow = Duration.ZERO)
        val holders = List(2) { Page("a", memory = quick).works() }
        // Served after "a", so the page "a" has in line is the next in line.
        Page("b", memory = quick).works().end()
        // In line, but not looking again until told to, as a waiting thread that hasn't woken yet.
        val look = CountDownLatch(1).also { releases += it }
        val own = ImageJob("a", quick)
        val taken =
            executor.submit<ImageMemory.Outcome> {
                quick.take(own, PAGE_BYTES, { false }) { wait ->
                    look.await()
                    wait()
                }
            }
        until { quick.inLine == 1 }
        holders[0].end()

        // There is room, but it is for the page in line, not for one that comes now.
        val other = Page("b", memory = quick).waits()

        look.countDown()
        assertEquals(ImageMemory.Outcome.TAKEN, taken.get(WAIT_SECONDS, TimeUnit.SECONDS))
        other.works().end()
        quick.giveBack(own)
        holders[1].end()
        assertEquals(0, quick.inUse)
    }

    @Test
    fun `a page larger than what is shared runs on its own`() {
        val small = Page("a").works()
        val large = Page("b", pixels = 4 * PAGE).waits()

        small.end()

        large.works()
        val next = Page("a").waits()
        large.end()
        next.works().end()
    }

    @Test
    fun `the requests of one call never wait for each other`() {
        val job = ImageJob("a", memory)
        val outer = Page("a", pixels = 3 * PAGE, job = job).works()

        val inner = Page("a", job = job).works()

        assertEquals(3 * PAGE_BYTES, memory.inUse)
        outer.end()
        // The call's other request is still at work.
        assertEquals(3 * PAGE_BYTES, memory.inUse)
        inner.end()
        assertEquals(0, memory.inUse)
    }

    @Test
    fun `a page that needs more goes before new ones`() {
        val growing = Page("a", more = PAGE).works()
        val second = Page("b", pixels = 2 * PAGE).works()
        val newcomer = Page("c").waits()

        growing.grow()
        until { memory.inLine == 2 }
        second.end()

        growing.hasGrown()
        newcomer.works()
        listOf(growing, newcomer).forEach { it.end() }
    }

    @Test
    fun `when all that hold memory need more one is refused and the other goes on`() {
        val first = Page("a", pixels = PAGE, more = PAGE).works()
        val second = Page("b", pixels = 2 * PAGE, more = PAGE).works()

        first.grow()
        until { memory.inLine == 1 }
        second.grow()

        // Whichever looks first is refused, and its memory lets the other go on.
        val outcomes = listOf(first, second).map { page -> runCatching { page.end() }.exceptionOrNull()?.cause }
        assertEquals(ImageException.Kind.BUSY, assertIs<ImageException>(outcomes.filterNotNull().single()).kind)
        assertEquals(0, memory.inUse)
    }

    @Test
    fun `memory comes back after an exception and the job can be used again`() {
        val job = ImageJob("a", memory)
        repeat(2) {
            assertFailsWith<IllegalStateException> {
                ImageWork(job).run {
                    ImageWork.decoding(PAGE, 1, 0, 0)
                    assertEquals(PAGE_BYTES, memory.inUse)
                    error("the extension failed")
                }
            }
            assertEquals(0, memory.inUse)
        }
    }

    @Test
    fun `small pictures take nothing`() {
        ImageWork(ImageJob("a", memory)).run {
            Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
            assertEquals(0, memory.inUse)
        }
    }

    @Test
    fun `a picture too large for the heap is refused by its header, on any thread`() {
        val huge = pngHeader(60_000, 60_000)
        val work = ImageWork(ImageJob("a"))

        val refused = assertFailsWith<ImageException> { work.run { BitmapFactory.decodeByteArray(huge, 0, huge.size) } }

        assertEquals(ImageException.Kind.TOO_LARGE, refused.kind)
        assertEquals(refused, work.refusal)
        assertFailsWith<ImageException> { BitmapFactory.decodeStream(huge.inputStream()) }
        assertFailsWith<ImageException> { Bitmap.createBitmap(60_000, 60_000, Bitmap.Config.ARGB_8888) }
        val file = Files.createTempFile("huge", ".png")
        try {
            Files.write(file, huge)
            assertFailsWith<ImageException> { BitmapFactory.decodeFile(file.toString()) }
        } finally {
            Files.delete(file)
        }
    }

    @Test
    fun `a damaged picture is still null, and noted`() {
        val damaged = pngHeader(20, 20)
        val work = ImageWork(ImageJob("a"))

        assertNull(work.run { BitmapFactory.decodeByteArray(damaged, 0, damaged.size) })

        assertTrue(work.unreadable)
        assertNull(work.refusal)
        assertNull(ImageWork.current())
    }

    @Test
    fun `the shares follow the heap`() {
        val large = ImageMemory.forHeap(heap = 1024 * MB, cache = 64 * MB)
        val small = ImageMemory.forHeap(heap = 460 * MB, cache = 64 * MB)

        assertTrue(small.atOnce < large.atOnce)
        assertTrue(large.atOnce < large.largest && large.largest < 1024 * MB - 160 * MB)
        assertTrue(ImageMemory.forHeap(heap = 100 * MB, cache = 64 * MB).atOnce > 0)
        assertFalse(ImageMemory.forHeap(heap = 460 * MB, cache = 0).atOnce <= small.atOnce)
    }

    private companion object {
        const val MB = 1024L * 1024

        /** A page's pixels: 24 MB of them, 72 with the bitmap drawn on and the encoder's copy. */
        const val PAGE = 6_000_000
        const val PAGE_BYTES = 3L * 4 * PAGE
        const val WAIT_SECONDS = 20L

        /** A PNG that ends after its header. */
        fun pngHeader(
            width: Int,
            height: Int,
        ): ByteArray {
            val header =
                ByteBuffer
                    .allocate(17)
                    .put("IHDR".toByteArray())
                    .putInt(width)
                    .putInt(height)
            header.put(byteArrayOf(8, 2, 0, 0, 0))
            val crc = CRC32().apply { update(header.array()) }.value.toInt()
            return ByteBuffer
                .allocate(33)
                .put(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
                .putInt(13)
                .put(header.array())
                .putInt(crc)
                .array()
        }
    }
}
