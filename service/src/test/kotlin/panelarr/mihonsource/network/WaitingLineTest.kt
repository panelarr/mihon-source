// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import org.junit.jupiter.api.AfterEach
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Who gets what a limit allows, when several wait for it. */
class WaitingLineTest {
    private val executor = Executors.newCachedThreadPool()
    private val line = WaitingLine()

    @AfterEach
    fun close() {
        executor.shutdownNow()
    }

    /** A request waiting in its own thread, that has stood in line at least once when this returns. */
    private inner class Waiting(
        take: () -> Long?,
    ) {
        val gone = AtomicBoolean()
        private val looked = CountDownLatch(1)
        private val looks = CountDownLatch(2)
        val result: Future<Boolean> =
            executor.submit<Boolean> {
                line.await(
                    isGone = {
                        looked.countDown()
                        looks.countDown()
                        gone.get()
                    },
                    take = take,
                )
            }

        init {
            assertTrue(looked.await(WAIT_SECONDS, TimeUnit.SECONDS))
        }

        /** Returns once the request has been round the wait again. */
        fun cameRound() = assertTrue(looks.await(WAIT_SECONDS, TimeUnit.SECONDS))

        fun taken(): Boolean = result.get(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    private fun takeWhen(open: AtomicBoolean): () -> Long? = { if (open.get()) null else Long.MAX_VALUE }

    @Test
    fun `only the first in line may take`() {
        val open = AtomicBoolean()
        val first = Waiting(takeWhen(open))
        val tried = AtomicBoolean()
        val second =
            Waiting {
                tried.set(true)
                null
            }

        second.cameRound()
        assertFalse(tried.get())

        line.update { open.set(true) }
        assertTrue(first.taken())
        assertTrue(second.taken())
    }

    @Test
    fun `one that gives up further back leaves no place behind`() {
        val open = AtomicBoolean()
        val first = Waiting(takeWhen(open))
        val leaver = Waiting { null }

        leaver.gone.set(true)
        assertFalse(leaver.taken())
        line.update { open.set(true) }
        assertTrue(first.taken())

        assertTrue(Waiting { null }.taken())
    }

    private companion object {
        const val WAIT_SECONDS = 10L
    }
}
