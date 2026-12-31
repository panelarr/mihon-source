// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asContextElement
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Response
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * What kind of answer the extension's code got last during one call into a source, so an answer
 * that couldn't be read can be described, and the sites' error answers, so a refusal can be
 * logged. Holds nothing of an answer's body or URL beyond what a [Refusal] may.
 *
 * Extensions run requests on threads of OkHttp's own, but create them on the call's, which is
 * where [listeners] ties a request to the call.
 */
class LastAnswer {
    enum class Way(
        val text: String,
    ) {
        DIRECT("not through the solver"),
        AFTER_SOLVING("from the site after a solver round"),
        SOLVER_COPY("the solver's copy"),
    }

    data class Kind(
        val status: Int,
        /** Without parameters; null when there was none or it isn't one. */
        val contentType: String?,
        val way: Way,
    ) {
        override fun toString() = "HTTP $status, ${contentType ?: "no content type"}, ${way.text}"
    }

    /** Null until a request was answered. */
    @Volatile
    var kind: Kind? = null
        private set

    /**
     * The status of the last answer that arrived from a site, also one the extension's code never
     * got back because an interceptor of its own failed on it.
     */
    @Volatile
    var status: Int? = null
        private set

    private val refusals = ConcurrentHashMap<Int, Refusal>()

    /** The answers something was remarked on, the last one for each host and status. */
    private val remarked = LinkedHashMap<Pair<String, Int>, Refusal>()
    private var ended = false

    /** The last error answer with [status] that arrived during the call, or null. */
    fun refusal(status: Int): Refusal? = refusals[status]

    /**
     * The call is over: the answers with a remark, for whoever reports the call. A remark made
     * after this is refused, as nothing would report it any more.
     */
    @Synchronized
    fun end(): List<Refusal> {
        ended = true
        return remarked.values.toList()
    }

    @Synchronized
    private fun keep(refusal: Refusal): Boolean {
        if (ended) return false
        refusals[refusal.status] = refusal
        remarked[refusal.host to refusal.status] = refusal
        return true
    }

    private fun arrived(response: Response) {
        status = response.code
        // A later answer replaces what was remarked on an earlier one with its status.
        Refusal.of(response)?.let { refusals[it.status] = it }
    }

    /** Makes requests created in a coroutine with this element report to this. */
    fun element(): ThreadContextElement<LastAnswer?> = current.asContextElement(this)

    companion object {
        private val current = ThreadLocal<LastAnswer?>()
        private val requests: MutableMap<Call, LastAnswer> = Collections.synchronizedMap(WeakHashMap())

        /** For the clients of sources. */
        val listeners =
            EventListener.Factory { call ->
                current.get()?.let {
                    requests[call] = it
                    Arrivals(it)
                } ?: EventListener.NONE
            }

        /** Notes that [call] is answered with [response]. */
        fun note(
            call: Call,
            response: Response,
            way: Way,
        ) {
            val type = response.header("Content-Type")?.toMediaTypeOrNull()?.let { "${it.type}/${it.subtype}" }
            requests[call]?.let {
                it.kind = Kind(response.code, type, way)
                // The solver's copy never arrived from the site, and an extension's own event
                // listener may have replaced ours.
                if (way == Way.SOLVER_COPY || it.refusals[response.code] == null) it.arrived(response) else it.status = response.code
            }
        }

        /**
         * Says what the networking made of the error answer [response] of [call]. False when nothing
         * will report it: the call isn't one of a source call's, or that call is already over.
         */
        fun remark(
            call: Call,
            response: Response,
            text: String,
        ): Boolean {
            val answer = requests[call] ?: return false
            val refusal = Refusal.of(response) ?: return false
            return answer.keep(refusal.copy(remark = text))
        }
    }

    private class Arrivals(
        private val answer: LastAnswer,
    ) : EventListener() {
        override fun responseHeadersEnd(
            call: Call,
            response: Response,
        ) {
            answer.arrived(response)
        }
    }
}
