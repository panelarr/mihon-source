// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.compat

import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The heap that pictures being worked on may take together. An [ImageJob] takes its part before
 * the pixels are allocated and gives it back when it ends, so opening several chapters whose
 * pages have to be put back together makes some of them wait instead of filling the heap.
 *
 * Jobs of different sources take turns. When all that hold something have done so for longer than
 * [slow], they may be waiting for a site, so a source that holds nothing then gets in as well, with
 * the room otherwise kept for a [largest] picture, even past a job next in line that still doesn't
 * fit. A job that turns out to need more goes before jobs
 * that hold nothing; when all that hold something wait for more, one is refused, as none of them
 * could ever go on.
 */
class ImageMemory(
    /** What all jobs may hold together, in bytes. */
    val atOnce: Long,
    /** What a single job may need. One that needs more than [atOnce] runs on its own. */
    val largest: Long,
    private val patience: Duration = Duration.ofSeconds(PATIENCE_SECONDS),
    private val slow: Duration = Duration.ofSeconds(SLOW_SECONDS),
) {
    internal enum class Outcome { TAKEN, BUSY, CANCELLED, TIMED_OUT }

    /** A job in line. One that needs more than [atOnce] is content with all of it, being alone then. */
    private inner class Place(
        val job: ImageJob,
        val needed: Long,
    ) {
        val wanted = needed.coerceAtMost(atOnce)
    }

    private class Held(
        val bytes: Long,
        val since: Long,
    )

    private val lock = ReentrantLock()
    private val moved = lock.newCondition()
    private val held = HashMap<ImageJob, Held>()
    private val waiting = ArrayList<Place>()

    /** When each source last got something, so that the one served longest ago goes first. */
    private val served = HashMap<Any, Long>()
    private var turn = 0L

    /** Bytes held now, for tests. */
    val inUse: Long get() = lock.withLock { inUse() }

    /** Jobs waiting now, for tests. */
    val inLine: Int get() = lock.withLock { waiting.size }

    /**
     * Makes [job] hold [wanted] bytes in all. [whileWaiting] is only used when it has to wait, and
     * runs the wait it is given.
     */
    internal fun take(
        job: ImageJob,
        wanted: Long,
        isGone: () -> Boolean,
        whileWaiting: (() -> Outcome) -> Outcome,
    ): Outcome {
        val place = Place(job, wanted)
        lock.withLock {
            waiting += place
            if (advance(place)) {
                leave(place)
                return Outcome.TAKEN
            }
        }
        try {
            return whileWaiting { await(place, isGone) }
        } finally {
            lock.withLock { leave(place) }
        }
    }

    internal fun giveBack(job: ImageJob) =
        lock.withLock {
            if (held.remove(job) != null) moved.signalAll()
        }

    private fun leave(place: Place) {
        waiting -= place
        moved.signalAll()
    }

    private fun await(
        place: Place,
        isGone: () -> Boolean,
    ): Outcome =
        lock.withLock {
            val until = System.nanoTime() + patience.toNanos()
            var outcome: Outcome? = null
            while (outcome == null) {
                outcome =
                    when {
                        isGone() -> Outcome.CANCELLED
                        advance(place) -> Outcome.TAKEN
                        (grows(place) && stuck()) || System.nanoTime() - until >= 0 -> Outcome.BUSY
                        else -> null
                    }
                if (outcome == null && !pause()) outcome = Outcome.CANCELLED
            }
            outcome
        }

    /** Waits for a change, or a moment: nothing signals that a request is gone. False when interrupted. */
    private fun pause(): Boolean =
        try {
            moved.await(GONE_CHECK_MILLIS, TimeUnit.MILLISECONDS)
            true
        } catch (
            @Suppress("SwallowedException") e: InterruptedException,
        ) {
            Thread.currentThread().interrupt()
            false
        }

    private fun inUse(): Long = held.values.sumOf { it.bytes }

    private fun free(): Long = atOnce - inUse()

    private fun more(place: Place): Long = place.wanted - (held[place.job]?.bytes ?: 0)

    private fun grows(place: Place): Boolean = place.job in held && more(place) > 0

    /** Takes what [place] is missing, if it is there and it is its turn. */
    private fun advance(place: Place): Boolean {
        val more = more(place)
        if (more <= 0) return true
        val itsTurn = grows(place) || isNext(place) || isNextBesideSlow(place)
        if (!itsTurn || !fits(place)) return false
        held[place.job] = Held(place.wanted, held[place.job]?.since ?: System.nanoTime())
        served[place.job.source] = ++turn
        moved.signalAll()
        return true
    }

    private fun fits(place: Place): Boolean = more(place) <= free() || fitsBesideSlow(place)

    private fun servedLongestAgo(places: List<Place>): Place? = places.minByOrNull { served[it.job.source] ?: 0 }

    private fun isNext(place: Place): Boolean = waiting.none(::grows) && place === servedLongestAgo(waiting)

    /**
     * Whether [place] may pass the next in line, which doesn't fit: that is then usually a slow source's
     * own job, waiting for what that source holds, and would otherwise hold up every other source. It
     * goes first again as soon as it fits. A job that holds something and waits for more isn't passed,
     * or what it waits for could keep going to others.
     */
    private fun isNextBesideSlow(place: Place): Boolean {
        val firstFits = servedLongestAgo(waiting)?.let(::fits) == true
        if (firstFits || waiting.any(::grows) || !fitsBesideSlow(place)) return false
        val holding = held.keys.mapTo(HashSet()) { it.source }
        return place === servedLongestAgo(waiting.filter { it.job.source !in holding })
    }

    private fun fitsBesideSlow(place: Place): Boolean {
        val now = System.nanoTime()
        return place.needed <= largest - inUse() &&
            held.all { (job, part) -> job.source != place.job.source && now - part.since > slow.toNanos() }
    }

    /** Whether every job that holds something waits for more than there is, so that none will ever give any back. */
    private fun stuck(): Boolean {
        val growing = waiting.filter(::grows)
        return growing.none { more(it) <= free() } && held.keys.all { job -> growing.any { it.job === job } }
    }

    companion object {
        private const val PATIENCE_SECONDS = 60L
        private const val SLOW_SECONDS = 10L
        private const val GONE_CHECK_MILLIS = 50L
        private const val MB = 1024L * 1024

        /** What the service itself keeps in the heap, without its cache. */
        private const val SERVICE = 64 * MB

        /**
         * For a heap of [heap] bytes, of which a result cache of [cache] bytes takes about two and a
         * half times that. Three fifths of what is left are for pictures at once, as everything else
         * still needs room and large arrays need it in one piece; a single picture may take more.
         */
        @Suppress("MagicNumber")
        fun forHeap(
            heap: Long,
            cache: Long,
        ): ImageMemory {
            val spare = (heap - SERVICE - cache * 5 / 2).coerceAtLeast(heap / 4)
            return ImageMemory(atOnce = spare * 3 / 5, largest = spare * 9 / 10)
        }
    }
}
