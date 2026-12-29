// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

/** A map of the [capacity] entries used last, safe to use from any thread. */
internal class RecentMap<K, V>(
    private val capacity: Int,
) {
    private val entries =
        object : LinkedHashMap<K, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > capacity
        }

    @Synchronized
    operator fun get(key: K): V? = entries[key]

    @Synchronized
    operator fun set(
        key: K,
        value: V,
    ) {
        entries[key] = value
    }

    /** Whether this put [key] there. */
    @Synchronized
    fun add(
        key: K,
        value: V,
    ): Boolean = entries.put(key, value) == null
}
