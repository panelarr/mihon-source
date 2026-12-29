// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerializationException
import panelarr.mihonsource.network.LastAnswer

/** Tells a source's answer that couldn't be read from its other failures, and describes it for the log. */
internal object UnreadableAnswer {
    private const val JSON_ACCESSORS = "kotlinx.serialization.json.JsonElementKt"
    private val SERIAL_NAME = Regex("""with serial name '([^']+)'""")

    /** The exception in [error]'s cause chain that says an answer couldn't be read, or null. */
    fun cause(error: Throwable): Throwable? =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }
            .firstOrNull { it is SerializationException || isWrongJsonShape(it) }

    /** What couldn't be read. Never has the exception's message, which can quote the answer. */
    @OptIn(ExperimentalSerializationApi::class)
    fun describe(
        error: Throwable,
        answer: LastAnswer.Kind?,
    ): String {
        val cause = cause(error)
        val missing = (cause as? MissingFieldException)?.let(::missing).orEmpty()
        return cause?.javaClass?.name + missing + answer?.let { "; last answer: $it" }.orEmpty()
    }

    /** The missing fields and the class they belong to. Both are the extension's names, not the site's. */
    @OptIn(ExperimentalSerializationApi::class)
    private fun missing(error: MissingFieldException): String {
        val type = SERIAL_NAME.find(error.message.orEmpty())?.let { " of ${it.groupValues[1]}" }.orEmpty()
        return ": no ${error.missingFields.joinToString()}$type"
    }

    // `jsonObject`, `jsonArray` and `jsonPrimitive` throw a plain IllegalArgumentException when
    // the JSON is something else, as a bare word or an HTML page without spaces parses as. Only
    // the frame that threw tells it from a rejected argument.
    private fun isWrongJsonShape(error: Throwable): Boolean =
        error.javaClass == IllegalArgumentException::class.java &&
            error.stackTrace.firstOrNull()?.let { it.className == JSON_ACCESSORS && it.methodName == "error" } == true
}
