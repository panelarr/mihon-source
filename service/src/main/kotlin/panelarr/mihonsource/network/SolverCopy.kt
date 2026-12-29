// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * The solver's own copy of a page as the answer to a request. The solver only opens the URL in
 * its browser, with none of the request's headers, and mostly reports status 200 whatever the
 * site said, so a copy isn't always the answer the request would have got.
 */
internal object SolverCopy {
    /** Whether a copy of its URL could answer [request]: the solver only GETs, and isn't logged in with its token. */
    fun couldAnswer(request: Request): Boolean = request.method == "GET" && request.header("Authorization") == null

    /** Why [solution]'s page isn't the answer to [request], or null when it is. */
    fun problem(
        request: Request,
        solution: Solution,
    ): String? {
        val html = solution.html ?: return "the solver sent no page"
        val text = BrowserViewer.rawText(html)
        val accept = request.header("Accept").orEmpty().lowercase()
        return when {
            text != null -> if (isError(text)) "the site answered the solver with an error" else null
            Challenges.isChallengePage(html) -> "the solver's page is a challenge too"
            "json" in accept && "html" !in accept -> "the solver got a web page instead of JSON"
            else -> null
        }
    }

    /** [solution]'s page as the answer to [request], when [problem] has none. */
    fun response(
        request: Request,
        solution: Solution,
    ): Response {
        val html = solution.html.orEmpty()
        val text = BrowserViewer.rawText(html)
        // Without its viewer page, an error body would look like a good answer, so it keeps the
        // solver's status.
        val code = solution.status.takeIf { it in SUCCESS || (text != null && it in ERRORS) } ?: HTTP_OK
        val type =
            when {
                text == null -> HTML
                text.trimStart().let { it.startsWith('{') || it.startsWith('[') } -> JSON
                else -> TEXT
            }
        return Response
            .Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("From solver")
            .header("Content-Type", type.toString())
            .body((text ?: html).toResponseBody(type))
            .build()
    }

    /**
     * Whether [text] is a JSON object that only reports an error: it says so, or it has nothing
     * but the fields such objects are made of.
     */
    private fun isError(text: String): Boolean {
        val answer = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return false
        val fields = answer.filterValues { !isEmpty(it) }
        val status = STATUS_FIELDS.firstNotNullOfOrNull { (fields[it] as? JsonPrimitive)?.intOrNull }
        val state = (fields["status"] as? JsonPrimitive)?.contentOrNull?.lowercase()
        val success = SUCCESS_FIELDS.firstNotNullOfOrNull { (answer[it] as? JsonPrimitive)?.booleanOrNull }
        return when {
            success == false || state in FAILED_STATES || status in FAILED_STATUSES || ERROR_FIELDS.any { it in fields } -> true
            success == true || status in SUCCESS -> false
            else -> fields.isNotEmpty() && fields.keys.all { it in STATUS_FIELDS || it in MESSAGE_FIELDS }
        }
    }

    private fun isEmpty(value: JsonElement): Boolean =
        when (value) {
            is JsonNull -> true
            is JsonObject -> value.isEmpty()
            is JsonArray -> value.isEmpty()
            is JsonPrimitive -> value.content.isEmpty() || value.booleanOrNull == false || value.intOrNull == 0
        }

    private const val HTTP_OK = 200
    private val SUCCESS = 200..299
    private val ERRORS = 300..599
    private val FAILED_STATUSES = 400..599
    private val FAILED_STATES = setOf("error", "fail", "failed", "failure")
    private val STATUS_FIELDS = listOf("status", "statusCode", "code")
    private val SUCCESS_FIELDS = listOf("success", "ok")
    private val ERROR_FIELDS = listOf("error", "errors")
    private val MESSAGE_FIELDS = setOf("message", "msg", "detail", "reason")
    private val HTML = "text/html; charset=utf-8".toMediaType()
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val TEXT = "text/plain; charset=utf-8".toMediaType()
}
