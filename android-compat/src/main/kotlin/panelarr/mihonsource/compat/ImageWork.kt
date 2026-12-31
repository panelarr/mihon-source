// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.compat

import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asContextElement
import java.util.concurrent.CopyOnWriteArrayList

/** Work on a picture that was refused or failed, whatever the extension's code makes of it. */
class ImageException(
    val kind: Kind,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {
    enum class Kind {
        /** It needs more memory than any may take: asking again won't help. */
        TOO_LARGE,

        /** Others took the memory for too long: asking again is right. */
        BUSY,
        CANCELLED,
        TIMED_OUT,

        /** What the site sent isn't a picture that can be decoded. */
        UNREADABLE,
    }
}

/**
 * What one call into a source, with all its requests, needs for pictures. It takes its part of
 * [ImageMemory] once, at the first picture that isn't small, and keeps it until the last piece of
 * work [begin] announced has [ended][end], also when the call was cancelled before that: the pixels
 * may be in use until then. After that it can be used again.
 */
class ImageJob(
    /** Jobs of one source share its turns. */
    internal val source: Any,
    private val memory: ImageMemory = ImageWork.memory,
) {
    /** Whether nobody wants the call's result any more. */
    @Volatile
    var isCancelled: () -> Boolean = { false }

    private var users = 0
    private var need = Need()
    private var granted = 0L

    /** Pixels decoded and drawn on so far, and the bytes decoding takes beside them. */
    private data class Need(
        val decoded: Long = 0,
        val created: Long = 0,
        val largest: Long = 0,
        val files: Long = 0,
    ) {
        /**
         * At its peak a page takes its decoded pixels, a bitmap of the same size to draw on (taken
         * into account before it is there), and a copy for the encoder.
         */
        val bytes get() = PIXEL_BYTES * (decoded + maxOf(created, decoded) + maxOf(largest, decoded)) + files
    }

    @Synchronized
    fun begin() {
        users++
    }

    @Synchronized
    fun end() {
        if (--users > 0) return
        need = Need()
        granted = 0
        memory.giveBack(this)
    }

    internal fun decoding(
        pixels: Long,
        fileBytes: Long,
        work: ImageWork,
    ) = grow(work) { it.copy(decoded = it.decoded + pixels, files = it.files + fileBytes) }

    internal fun creating(
        pixels: Long,
        work: ImageWork,
    ) = grow(work) { it.copy(created = it.created + pixels, largest = maxOf(it.largest, pixels)) }

    private fun grow(
        work: ImageWork,
        change: (Need) -> Need,
    ) {
        val wanted =
            synchronized(this) {
                val next = change(need)
                ImageWork.checkSize(next.bytes, memory)
                need = next
                if (next.bytes <= maxOf(granted, SMALL)) return
                next.bytes
            }
        val outcome = memory.take(this, wanted, { isCancelled() || work.isGone() }, work::waiting)
        when (outcome) {
            ImageMemory.Outcome.TAKEN -> synchronized(this) { granted = maxOf(granted, wanted) }

            ImageMemory.Outcome.BUSY -> throw ImageException(
                ImageException.Kind.BUSY,
                "too many pages are being put together at once; try again",
            )

            ImageMemory.Outcome.CANCELLED -> throw ImageException(ImageException.Kind.CANCELLED, "Canceled")

            ImageMemory.Outcome.TIMED_OUT -> throw ImageException(ImageException.Kind.TIMED_OUT, "timeout")
        }
    }

    internal companion object {
        const val PIXEL_BYTES = 4L

        /** Jobs needing no more than this, for covers and icons, take no part and never wait. */
        const val SMALL = 4L * 1024 * 1024
    }
}

/**
 * A thread's work for an [ImageJob]: one request, or the call itself. The graphics stand-ins find
 * it through the thread, so it covers what an extension does in its interceptors, in the call and
 * in coroutines started from it, but not on threads of its own.
 */
class ImageWork(
    val job: ImageJob,
    private val isCancelled: () -> Boolean = { false },
    /** Stops the request's clock and returns what starts it again; null when its time was already up. */
    private val stopClock: () -> (() -> Unit)? = { {} },
) {
    private var parent: ImageWork? = null
    private val beforeWaiting = CopyOnWriteArrayList<() -> Unit>()

    /** Why a picture was refused, kept in case the extension's code hides it. */
    @Volatile
    var refusal: ImageException? = null
        private set

    /** Whether a picture couldn't be decoded. Extensions seldom expect that and fail on the null they get. */
    @Volatile
    var unreadable = false
        private set

    /** Calls [action] when this has to wait, to give back what it should not hold meanwhile. */
    fun beforeWaiting(action: () -> Unit) {
        beforeWaiting += action
    }

    /** Runs [block] on this thread as this work. */
    fun <T> run(block: () -> T): T {
        val previous = current.get()
        parent = previous
        job.begin()
        current.set(this)
        try {
            return block()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
            job.end()
        }
    }

    /** Makes a coroutine run as this work. The caller tells [job] when it begins and ends. */
    fun element(): ThreadContextElement<ImageWork?> = current.asContextElement(this)

    internal fun isGone(): Boolean = generateSequence(this) { it.parent }.any { it.isCancelled() }

    internal fun waiting(wait: () -> ImageMemory.Outcome): ImageMemory.Outcome {
        val all = generateSequence(this) { it.parent }.toList()
        val clocks = ArrayList<() -> Unit>()
        try {
            for (work in all) clocks += work.stopClock() ?: return ImageMemory.Outcome.TIMED_OUT
            all.forEach { work -> work.beforeWaiting.forEach { it() } }
            return wait()
        } finally {
            clocks.forEach { it() }
        }
    }

    companion object {
        private val current = ThreadLocal<ImageWork?>()
        private const val MB = 1024L * 1024

        /** The part of the file size that may be the picture's: it is held twice while decoding. */
        private const val FILE_COPIES = 2

        /** The JVM allows a few elements less than the largest index. */
        private const val LARGEST_ARRAY = Int.MAX_VALUE - 16L

        /** Set by the host when it knows how much of the heap it needs itself. */
        @Volatile
        var memory: ImageMemory = ImageMemory.forHeap(Runtime.getRuntime().maxMemory(), 0)

        fun current(): ImageWork? = current.get()

        /** The largest picture file worth reading, in bytes. */
        @JvmStatic
        fun largestFile(): Int = (memory.largest / FILE_COPIES).coerceAtMost(LARGEST_ARRAY).toInt()

        /** A picture's file turned out to be larger than [largestFile]. */
        @JvmStatic
        fun refuseFile(): Nothing =
            refusing {
                throw tooLarge("its file is larger than ${largestFile() / MB} MB")
            }

        /** Before a picture of [width] x [height] is decoded, taking [extra] bytes beside its file and pixels. */
        @JvmStatic
        fun decoding(
            width: Int,
            height: Int,
            fileBytes: Int,
            extra: Long,
        ) = refusing {
            val pixels = width.toLong() * height
            val beside = fileBytes.toLong() * FILE_COPIES + extra
            val work = current.get()
            // On a thread nobody knows, only the size can be looked at.
            if (work == null) checkSize(pixels * ImageJob.PIXEL_BYTES + beside, memory) else work.job.decoding(pixels, beside, work)
        }

        /** Before an empty bitmap of [width] x [height] is made. */
        @JvmStatic
        fun creating(
            width: Int,
            height: Int,
        ) = refusing {
            val pixels = width.toLong() * height
            val work = current.get()
            if (work == null) checkSize(pixels * ImageJob.PIXEL_BYTES, memory) else work.job.creating(pixels, work)
        }

        /** A picture couldn't be decoded. */
        @JvmStatic
        fun unreadable() {
            current.get()?.unreadable = true
        }

        internal fun checkSize(
            bytes: Long,
            memory: ImageMemory,
        ) {
            if (bytes > memory.largest) throw tooLarge("it needs about ${bytes / MB} MB, and one page may take ${memory.largest / MB} MB")
        }

        private fun tooLarge(why: String) =
            ImageException(ImageException.Kind.TOO_LARGE, "a picture is too large for the service's memory: $why")

        private fun <T> refusing(block: () -> T): T =
            try {
                block()
            } catch (e: ImageException) {
                current.get()?.refusal = e
                throw e
            }
    }
}
