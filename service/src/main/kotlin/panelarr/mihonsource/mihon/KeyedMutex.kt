// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * A mutex per key: calls for one key run one after another, in the order they asked, and calls
 * for different keys don't wait for each other. A key is forgotten once nobody uses it. A
 * cancelled caller stops waiting, or releases the key once its own work has ended.
 */
internal class KeyedMutex<K : Any> {
    private class Entry {
        val mutex = Mutex()

        // Changed only inside the map's compute, which is atomic per key.
        @Volatile
        var users = 0
    }

    private val entries = ConcurrentHashMap<K, Entry>()

    /** How many keys are in use. */
    val size: Int get() = entries.size

    /** How many calls are waiting behind another one for [key]. */
    fun waiting(key: K): Int = entries[key]?.let { if (it.mutex.isLocked) it.users - 1 else 0 } ?: 0

    suspend fun <T> withLock(
        key: K,
        block: suspend () -> T,
    ): T {
        val entry = entries.compute(key) { _, known -> (known ?: Entry()).also { it.users++ } }!!
        try {
            return entry.mutex.withLock { block() }
        } finally {
            entries.compute(key) { _, known -> known?.takeIf { --it.users > 0 } }
        }
    }
}
