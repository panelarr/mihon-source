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
import kotlinx.serialization.json.jsonObject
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
            "json" in accept && "html" !in accept && "*/*" !in accept -> "the solver got a web page instead of JSON"
            else -> null
        }
    }

    /** Whether the site answered the solver with an error object. */
    fun isError(solution: Solution): Boolean = solution.html?.let(BrowserViewer::rawText)?.let(::isError) == true

    /**
     * Whether the site answered the solver with an error object that may be about this page alone:
     * neither it nor the status the solver reports refuses the caller. The object's status can be
     * in its own fields, or in the `error` or `errors` it has, as a number or as text.
     */
    fun isPageError(solution: Solution): Boolean {
        if (solution.status in CALLER_REFUSALS) return false
        val answer = solution.html?.let(BrowserViewer::rawText)?.takeIf(::isError) ?: return false
        val fields = Json.parseToJsonElement(answer).jsonObject
        return statusCodes(fields).none { it in CALLER_REFUSALS }
    }

    /** Whether [response] is an error object. */
    fun isError(response: Response): Boolean =
        runCatching { response.peekBody(PEEK_BYTES).string() }.getOrNull()?.let { isError(it.removePrefix("\uFEFF")) } == true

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
     * but the fields such objects are made of. In doubt it isn't one, as a good answer taken for
     * an error breaks a source that works.
     */
    private fun isError(text: String): Boolean {
        val answer = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return false
        // An empty list or object is an answer too, such as a search without results.
        val fields = answer.filterValues { it !is JsonNull }
        val reportsOnly = fields.isNotEmpty() && fields.all { (name, value) -> isReport(name, value) }
        // `code` is also a field of things that have one, such as a room number.
        val status =
            fields.number("status") ?: fields.number("statusCode") ?: fields.number("code").takeIf { reportsOnly }
        val state = fields.text("status")
        val success = SUCCESS_FIELDS.firstNotNullOfOrNull { (fields[it] as? JsonPrimitive)?.booleanOrNull }
        return when {
            success == false || state in FAILED_STATES || status in FAILED_STATUSES -> true
            ERROR_FIELDS.any { name -> fields[name]?.let { !isEmpty(it) } == true } -> true
            success == true || saysSuccess(fields) -> false
            else -> reportsOnly || isFailureBesideEmpty(fields)
        }
    }

    /** A code and a message that report a failure, beside nothing but empty lists or objects. */
    private fun isFailureBesideEmpty(fields: Map<String, JsonElement>): Boolean {
        val said = fields.filterValues { !(it is JsonObject && it.isEmpty()) && !(it is JsonArray && it.isEmpty()) }
        return said.number("code") in FAILED_STATUSES &&
            said.keys.any { it in MESSAGE_FIELDS } &&
            said.all { (name, value) -> isReport(name, value) }
    }

    /** Whether the field is one that error objects are made of. A message is one only as text. */
    private fun isReport(
        name: String,
        value: JsonElement,
    ): Boolean = value is JsonPrimitive && (name in STATUS_FIELDS || name in SUCCESS_FIELDS || (name in MESSAGE_FIELDS && value.isString))

    private fun saysSuccess(fields: Map<String, JsonElement>): Boolean =
        fields.text("status") in SUCCESS_STATES ||
            STATUS_FIELDS.any { name -> fields.number(name)?.let { it == 0 || it in SUCCESS } == true } ||
            MESSAGE_FIELDS.any { fields.text(it) in SUCCESS_STATES }

    /** The status codes [fields] gives for itself, and those of the `error` and `errors` it may have instead. */
    private fun statusCodes(fields: Map<String, JsonElement>): List<Int> =
        fields.filterKeys { it in STATUS_CODE_FIELDS }.values.mapNotNull(::codeOf) +
            ERROR_FIELDS.flatMap { name -> fields[name]?.let(::errorCodes).orEmpty() }

    /** The status codes of an error that is a plain number, text, an object or a list of them. */
    private fun errorCodes(value: JsonElement): List<Int> =
        when (value) {
            is JsonObject -> statusCodes(value)
            is JsonArray -> value.flatMap(::errorCodes)
            is JsonPrimitive -> listOfNotNull(codeOf(value))
        }

    /** A status code as a number or as text, such as `"403"`. */
    private fun codeOf(value: JsonElement): Int? = (value as? JsonPrimitive)?.intOrNull

    private fun Map<String, JsonElement>.number(name: String): Int? = (get(name) as? JsonPrimitive)?.intOrNull

    private fun Map<String, JsonElement>.text(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull?.lowercase()

    private fun isEmpty(value: JsonElement): Boolean =
        when (value) {
            is JsonNull -> true
            is JsonObject -> value.isEmpty()
            is JsonArray -> value.isEmpty()
            is JsonPrimitive -> value.content.isEmpty() || value.booleanOrNull == false || value.intOrNull == 0
        }

    private const val HTTP_OK = 200

    /** How much of a response is read to tell an error object; they are small. */
    private const val PEEK_BYTES = 64L * 1024
    private val SUCCESS = 200..299

    /** Not logged in, forbidden, too many requests, unavailable: about whoever asks, not about one page. */
    private val CALLER_REFUSALS = setOf(401, 403, 429, 503)
    private val ERRORS = 300..599
    private val FAILED_STATUSES = 400..599
    private val FAILED_STATES = setOf("error", "fail", "failed", "failure")
    private val SUCCESS_STATES = setOf("true", "ok", "success")
    private val STATUS_FIELDS = listOf("status", "statusCode", "code")
    private val STATUS_CODE_FIELDS = setOf("status", "statusCode", "status_code", "code")
    private val SUCCESS_FIELDS = listOf("success", "ok")
    private val ERROR_FIELDS = listOf("error", "errors")
    private val MESSAGE_FIELDS = setOf("message", "msg", "detail", "reason")
    private val HTML = "text/html; charset=utf-8".toMediaType()
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val TEXT = "text/plain; charset=utf-8".toMediaType()
}
