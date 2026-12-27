// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class KeyedMutexTest {
    private val locks = KeyedMutex<String>()

    @Test
    fun `one key at a time, other keys side by side, and unused keys are forgotten`() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val first = async(start = CoroutineStart.UNDISPATCHED) { locks.withLock("a") { gate.await() } }
            val second = async(start = CoroutineStart.UNDISPATCHED) { locks.withLock("a") { "second" } }
            assertEquals(1, locks.waiting("a"))
            assertFalse(second.isCompleted)
            assertEquals("other", locks.withLock("b") { "other" })
            assertEquals(1, locks.size)
            gate.complete(Unit)
            first.await()
            assertEquals("second", second.await())
            assertEquals(0, locks.size)
        }

    @Test
    fun `a cancelled waiter or holder doesn't block the next`() =
        runBlocking {
            val never = CompletableDeferred<Unit>()
            val holder = async(start = CoroutineStart.UNDISPATCHED) { locks.withLock("a") { never.await() } }
            val gone = async(start = CoroutineStart.UNDISPATCHED) { locks.withLock("a") { "gone" } }
            val next = async(start = CoroutineStart.UNDISPATCHED) { locks.withLock("a") { "next" } }
            gone.cancelAndJoin()
            assertEquals(1, locks.waiting("a"))
            assertFalse(next.isCompleted)
            holder.cancelAndJoin()
            assertEquals("next", next.await())
            assertEquals(0, locks.size)
        }

    @Test
    fun `a failure releases the key`() =
        runBlocking {
            assertFailsWith<IllegalStateException> { locks.withLock("a") { error("boom") } }
            assertEquals(0, locks.size)
        }
}
