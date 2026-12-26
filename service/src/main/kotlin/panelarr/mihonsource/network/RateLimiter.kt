// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil

/**
 * The requests waiting for a limit, first come first served. Nothing is reserved for a waiter:
 * one whose request is gone (cancelled, or out of time) leaves having taken nothing.
 */
internal class WaitingLine(
    private val pause: (Condition, Long) -> Unit = { moved, nanos -> moved.await(nanos, TimeUnit.NANOSECONDS) },
) {
    private val lock = ReentrantLock()
    private val moved = lock.newCondition()
    private val line = ArrayDeque<Any>()

    /**
     * Waits for this request's turn, then until [take] takes what the limit allows and returns
     * null; else it returns how many nanoseconds may pass before trying again. False when
     * [isGone] turned true first. A call's timeout and cancellation only set a flag on a
     * blocking call, so it is looked at from time to time.
     */
    fun await(
        isGone: () -> Boolean,
        take: () -> Long?,
    ): Boolean =
        lock.withLock {
            val place = Any()
            line.addLast(place)
            try {
                var taken = false
                while (!taken && !isGone()) {
                    val delay = if (line.first() === place) take() else GONE_CHECK_NANOS
                    if (delay == null) {
                        taken = true
                    } else {
                        pause(moved, delay.coerceAtMost(GONE_CHECK_NANOS))
                    }
                }
                taken
            } finally {
                line.remove(place)
                moved.signalAll()
            }
        }

    /** Makes a [change] to what the limit allows, and lets the waiting requests see it. */
    fun update(change: () -> Unit) =
        lock.withLock {
            change()
            moved.signalAll()
        }

    private companion object {
        val GONE_CHECK_NANOS = TimeUnit.MILLISECONDS.toNanos(50)
    }
}

/**
 * A token bucket: [requests] per [periodNanos], plus up to [burst] saved-up requests.
 * [acquire] blocks until a request may go, like the rate limiting extensions do
 * themselves (requests run on OkHttp's threads, so blocking is fine).
 */
class RateLimiter(
    private val requests: Int,
    private val periodNanos: Long,
    private val burst: Int = 0,
    private val nanoTime: () -> Long = System::nanoTime,
    sleep: ((Long) -> Unit)? = null,
) {
    private val capacity = (requests + burst).toDouble()
    private val nanosPerToken = periodNanos.toDouble() / requests
    private var tokens = capacity
    private var last = nanoTime()
    private val line = if (sleep == null) WaitingLine() else WaitingLine { _, nanos -> sleep(nanos) }

    init {
        require(requests > 0 && periodNanos > 0 && burst >= 0) { "invalid rate limit" }
    }

    /** Waits for a token and takes it. False, with no token used, when [isGone] turned true first. */
    fun acquire(isGone: () -> Boolean = { false }): Boolean =
        line.await(isGone) {
            refill()
            if (tokens >= 1.0) {
                tokens -= 1.0
                null
            } else {
                ceil((1.0 - tokens) * nanosPerToken).toLong()
            }
        }

    private fun refill() {
        val now = nanoTime()
        tokens = (tokens + (now - last) / nanosPerToken).coerceAtMost(capacity)
        last = now
    }

    fun matches(settings: RateLimitSettings): Boolean =
        settings.requests == requests && TimeUnit.MILLISECONDS.toNanos(settings.periodMillis) == periodNanos && settings.burst == burst

    companion object {
        fun of(settings: RateLimitSettings) =
            RateLimiter(settings.requests, TimeUnit.MILLISECONDS.toNanos(settings.periodMillis), settings.burst)
    }
}

/** At most [permits] requests at once. Like [RateLimiter], a request that is gone takes none. */
class ConcurrencyLimit(
    val permits: Int,
) {
    private val line = WaitingLine()
    private var taken = 0

    /** Waits for a permit and takes it. False, with none taken, when [isGone] turned true first. */
    fun acquire(isGone: () -> Boolean): Boolean =
        line.await(isGone) {
            if (taken < permits) {
                taken++
                null
            } else {
                Long.MAX_VALUE
            }
        }

    fun release() = line.update { taken-- }
}
