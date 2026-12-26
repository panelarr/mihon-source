// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import java.util.concurrent.atomic.AtomicLong

/**
 * Orders cookie clears and imports against the work running meanwhile. An HTTP exchange that
 * started before a clear may answer after it, and its cookies belong to the login that was
 * cleared: jars refuse them. A position in this order is a "mark".
 */
object CookieClears {
    private val latest = AtomicLong()
    private val started = ThreadLocal<Long?>()

    /** Runs a request's whole exchange: cookies it stores are refused by jars cleared since it began. */
    fun <T> during(block: () -> T): T {
        val outer = started.get()
        started.set(latest.get())
        try {
            return block()
        } finally {
            started.set(outer)
        }
    }

    /** The mark the current thread's work started at. Outside [during] nothing is older than any clear. */
    internal fun startedAt(): Long = started.get() ?: Long.MAX_VALUE

    internal fun next(): Long = latest.incrementAndGet()
}
