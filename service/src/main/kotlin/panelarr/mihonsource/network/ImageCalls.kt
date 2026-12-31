// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import okhttp3.Call
import okhttp3.Response
import okio.AsyncTimeout
import panelarr.mihonsource.compat.ImageException
import panelarr.mihonsource.compat.ImageJob
import panelarr.mihonsource.compat.ImageWork
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

/**
 * Ties the picture work extensions do in their interceptors to the call into the source that
 * made the request. All requests of one call share its [ImageJob], also on OkHttp's threads, so
 * none can wait for memory another of them holds. A request made outside any call has its own.
 */
internal object ImageCalls {
    private val jobs: MutableMap<Call, ImageJob> = Collections.synchronizedMap(WeakHashMap())

    /** To be told on the thread that creates [call]. */
    fun created(call: Call) {
        ImageWork.current()?.let { jobs[call] = it.job }
    }

    /** Runs [call]'s [exchange]. What it was refused for fails it, also when the extension's code went on regardless. */
    fun during(
        call: Call,
        sourceId: Long?,
        exchange: () -> Response,
    ): Response {
        val job = jobs[call] ?: ImageWork.current()?.job ?: ImageJob(sourceId ?: "unknown")
        val work = ImageWork(job, call::isCanceled, Clock(call)::stop)
        val response =
            try {
                work.run(exchange)
            } catch (e: IOException) {
                throw work.refusal?.let(::failure) ?: e
            }
        val refusal = work.refusal ?: return response
        response.close()
        throw failure(refusal)
    }

    /** What to report for [error], thrown by an extension's code: more than that it met a null when a picture was damaged. */
    fun explain(error: Exception): Exception =
        if (error !is ImageException && ImageWork.current()?.unreadable == true) {
            ImageException(ImageException.Kind.UNREADABLE, "the source sent a picture that couldn't be read", error)
        } else {
            error
        }

    private fun failure(refusal: ImageException): IOException =
        when (refusal.kind) {
            // As OkHttp reports them.
            ImageException.Kind.CANCELLED -> IOException("Canceled")

            ImageException.Kind.TIMED_OUT -> InterruptedIOException("timeout")

            else -> IOException(refusal.message, refusal)
        }

    /** A call's time limit, which is for the site: waiting for memory doesn't count towards it. */
    private class Clock(
        private val call: Call,
    ) {
        private val started = System.nanoTime()
        private var stopped = 0L

        fun stop(): (() -> Unit)? {
            val timer = call.timeout() as AsyncTimeout
            val limit = timer.timeoutNanos()
            if (timer.exit()) return null
            if (limit == 0L) return {}
            val from = System.nanoTime()
            val left = (limit - (from - started - stopped)).coerceAtLeast(1)
            return {
                stopped += System.nanoTime() - from
                timer.timeout(left, TimeUnit.NANOSECONDS)
                timer.enter()
                // Only what is left counts now, but others may still ask for the limit.
                timer.timeout(limit, TimeUnit.NANOSECONDS)
            }
        }
    }
}
