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

/**
 * What kind of answer the extension's code got last during one call into a source, so an answer
 * that couldn't be read can be described. Never holds anything of the answer itself or its URL.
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
                it.status = response.code
            }
        }
    }

    private class Arrivals(
        private val answer: LastAnswer,
    ) : EventListener() {
        override fun responseHeadersEnd(
            call: Call,
            response: Response,
        ) {
            answer.status = response.code
        }
    }
}
