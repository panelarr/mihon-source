// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Turns by key, each gate dropped once nobody holds or waits for it. Loads of one host in one
 * context take turns, as solves of one host do, so the second load finds the cookies the
 * first one earned (a passed challenge, say) instead of facing the same page again.
 */
class HostGates {
    private val gates = ConcurrentHashMap<String, Gate>()

    /** Waits until nobody else holds [key]'s turn, and takes it. The caller closes it. */
    suspend fun enter(key: String): Turn {
        val gate = join(key)
        var entered = false
        try {
            gate.mutex.lock()
            entered = true
            return Turn(key, gate)
        } finally {
            if (!entered) leave(key)
        }
    }

    /** Takes [key]'s turn if it's free now, else null. The caller closes it. */
    fun tryEnter(key: String): Turn? {
        val gate = join(key)
        if (gate.mutex.tryLock()) return Turn(key, gate)
        leave(key)
        return null
    }

    private fun join(key: String): Gate = gates.compute(key) { _, existing -> (existing ?: Gate()).also { it.users++ } }!!

    private fun leave(key: String) {
        gates.computeIfPresent(key) { _, gate -> gate.also { it.users-- }.takeIf { it.users > 0 } }
    }

    /** A held turn; closing it (more than once does nothing) lets the next one in. */
    inner class Turn internal constructor(
        private val key: String,
        private val gate: Gate,
    ) : AutoCloseable {
        private val closed = AtomicBoolean()

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            gate.mutex.unlock()
            leave(key)
        }
    }

    /** A key's lock and how many hold or wait for it, counted only inside the map's compute calls. */
    internal class Gate {
        val mutex = Mutex()
        var users = 0
    }
}

/** One view's turns at [gates]: only its newest load is worth waiting for. */
internal class LoadTurns(
    private val gates: HostGates,
) {
    /** The load (or stop) asked for last, which replaces any load before it. */
    @Volatile private var newest: Any? = null

    /** The wait of a load for its turn. */
    @Volatile private var waiting: Job? = null

    /** Notes [command], a load or a stop, and ends the wait of the load it replaces. Call it before queueing [command]. */
    fun replace(command: Any) {
        newest = command
        waiting?.cancel()
    }

    /** Waits for [key]'s turn for [load]. Null when it was replaced before or meanwhile. */
    suspend fun await(
        key: String,
        load: Any,
    ): HostGates.Turn? =
        coroutineScope {
            var turn: HostGates.Turn? = null
            var kept = false
            val wait = launch { turn = gates.enter(key) }
            waiting = wait
            try {
                // Replaced before [waiting] was set.
                if (newest !== load) wait.cancel()
                wait.join()
                kept = !wait.isCancelled
            } finally {
                waiting = null
                if (!kept) {
                    withContext(NonCancellable) { wait.cancelAndJoin() }
                    turn?.close()
                }
            }
            turn.takeIf { kept }
        }
}
