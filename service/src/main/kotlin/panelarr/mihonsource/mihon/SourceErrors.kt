// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import com.google.protobuf.Any
import com.google.protobuf.Duration
import com.google.rpc.Code
import com.google.rpc.ErrorInfo
import com.google.rpc.RetryInfo
import eu.kanade.tachiyomi.network.HttpException
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.protobuf.StatusProto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.StreamResetException
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import panelarr.mihonsource.compat.ImageException
import panelarr.mihonsource.network.ChallengeException
import panelarr.mihonsource.network.LastAnswer
import panelarr.mihonsource.network.Refusal
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException

/**
 * Turns what a source throws into a gRPC status with a google.rpc.ErrorInfo whose reason
 * is one of the contract's (CLOUDFLARE_CHALLENGE, RATE_LIMITED, SOURCE_DOWN, NOT_FOUND,
 * LOGIN_REQUIRED, UNSUPPORTED).
 */
@Suppress("TooManyFunctions")
object SourceErrors {
    const val DOMAIN = "source.panelarr"

    /** A failure reason health reports for WebView sources whose browser service is unreachable. */
    const val WEBVIEW_UNAVAILABLE = "WEBVIEW_UNAVAILABLE"

    /** The [DETAIL] of a WebView refused because nobody could tell which source it worked for. */
    const val WEBVIEW_SOURCE_UNKNOWN = "WEBVIEW_SOURCE_UNKNOWN"

    /** The ErrorInfo metadata key that refines a contract reason, e.g. with [WEBVIEW_UNAVAILABLE]. */
    const val DETAIL = "detail"
    private val log = LoggerFactory.getLogger(SourceErrors::class.java)
    private const val DEFAULT_RETRY_SECONDS = 30L
    private const val REPORTED = 500
    private val reported = RecentMap<Pair<String, String>, Unit>(REPORTED)

    @Suppress("CyclomaticComplexMethod")
    fun toStatus(
        error: Throwable,
        sourceId: Long,
        /** What the source's code was answered last during the call, if known. */
        answer: LastAnswer.Kind? = null,
        /** The status of the last answer that arrived from a site during the call, if known. */
        arrived: Int? = answer?.status,
        /** The extension the source is from, and which version of it. */
        extension: String = "",
        /** How long a site asked to wait when it last answered the call with a status, if it did. */
        retryAfter: (Int) -> Long? = { null },
    ): StatusException {
        if (error is StatusException) return error
        if (error is CancellationException && error !is TimeoutCancellationException) throw error
        MissingInService.find(error, extension)?.let { return missing(it, error, sourceId, arrived, extension) }
        val cause = rootCause(error)
        return when {
            error is TimeoutCancellationException || cause is SocketTimeoutException || cause is TimeoutException ||
                callTimedOut(error) -> {
                status(Code.UNAVAILABLE, "SOURCE_DOWN", "the source timed out")
            }

            cause is ImageException -> {
                image(cause, sourceId)
            }

            cause is ChallengeException -> {
                status(Code.UNAVAILABLE, "CLOUDFLARE_CHALLENGE", cause.message ?: "blocked by a challenge")
            }

            cause is HttpException -> {
                http(cause.code, retryAfter)
            }

            cause is UnsupportedOperationException || cause is NotImplementedError -> {
                status(Code.UNIMPLEMENTED, "UNSUPPORTED", cause.message?.takeIf { it.isNotBlank() } ?: "the source doesn't support this")
            }

            cause is UnknownHostException || cause is IOException -> {
                status(Code.UNAVAILABLE, "SOURCE_DOWN", "couldn't reach the source: ${cause.message}")
            }

            // Parse failures are IllegalArgumentExceptions too, but it's the source's
            // answer that couldn't be read, not the caller's request.
            UnreadableAnswer.cause(error) != null -> {
                log.warn("Source {} sent an answer that couldn't be read ({})", sourceId, UnreadableAnswer.describe(error, answer))
                unreadableStatus(answer, retryAfter)
            }

            cause is IllegalArgumentException -> {
                status(Code.INVALID_ARGUMENT, null, cause.message ?: "invalid request")
            }

            else -> {
                log.warn("Source {} failed", sourceId, error)
                status(Code.INTERNAL, null, "the source failed: ${cause.javaClass.simpleName}: ${cause.message}")
            }
        }
    }

    /** A picture the extension works on: too large for good, in line for too long, or damaged. */
    private fun image(
        error: ImageException,
        sourceId: Long,
    ): StatusException {
        log.warn("Source {} couldn't work on a picture: {}", sourceId, error.message)
        return when (error.kind) {
            ImageException.Kind.TOO_LARGE -> unsupported(error.message.orEmpty())

            ImageException.Kind.UNREADABLE -> status(Code.UNAVAILABLE, "SOURCE_DOWN", error.message.orEmpty())

            ImageException.Kind.TIMED_OUT -> status(Code.UNAVAILABLE, "SOURCE_DOWN", "the source timed out")

            // Like a busy title: it says nothing about the source.
            ImageException.Kind.BUSY, ImageException.Kind.CANCELLED -> status(Code.ABORTED, null, error.message.orEmpty())
        }
    }

    /**
     * The extension needs something this service doesn't have, which asking again won't change.
     * Extensions often get there while handling an error answer, so that one is named too.
     */
    private fun missing(
        what: String,
        error: Throwable,
        sourceId: Long,
        arrived: Int?,
        extension: String,
    ): StatusException {
        val site =
            arrived
                ?.takeIf { it >= FIRST_ERROR }
                ?.let { "; the site's last answer was HTTP $it" }
                .orEmpty()
        // Every call of a broken extension ends here, so the warning comes once for each missing thing.
        val first = reported.add((extension.ifEmpty { sourceId.toString() }) to what, Unit)
        val level = if (first) Level.WARN else Level.DEBUG
        log.atLevel(level).log("Source {} needs something the service doesn't have: {}{}", sourceId, what, site)
        log.debug("Source {} failed", sourceId, error)
        return unsupported("this extension needs something the service doesn't have: $what$site")
    }

    /** An error or a stand-in the extension took for the answer is told as what it was. */
    private fun unreadableStatus(
        answer: LastAnswer.Kind?,
        retryAfter: (Int) -> Long?,
    ): StatusException =
        when {
            answer != null && answer.status >= FIRST_ERROR -> {
                http(answer.status, retryAfter)
            }

            answer?.way == LastAnswer.Way.SOLVER_COPY -> {
                status(
                    Code.UNAVAILABLE,
                    "CLOUDFLARE_CHALLENGE",
                    "the site answers with an anti-bot challenge, and the source couldn't read the solver's copy of the answer",
                )
            }

            else -> {
                status(Code.UNAVAILABLE, "SOURCE_DOWN", "the source sent an answer that couldn't be read")
            }
        }

    private fun http(
        code: Int,
        retryAfter: (Int) -> Long?,
    ): StatusException =
        when (code) {
            HTTP_NOT_FOUND, HTTP_GONE -> {
                status(Code.NOT_FOUND, "NOT_FOUND", "the source answered HTTP $code")
            }

            HTTP_TOO_MANY -> {
                status(
                    Code.RESOURCE_EXHAUSTED,
                    "RATE_LIMITED",
                    "the source is rate limiting (HTTP 429)",
                    retryAfter(code) ?: DEFAULT_RETRY_SECONDS,
                )
            }

            HTTP_UNAUTHORIZED -> {
                status(Code.UNAUTHENTICATED, "LOGIN_REQUIRED", "the source needs a login (HTTP 401)")
            }

            HTTP_FORBIDDEN -> {
                status(Code.PERMISSION_DENIED, "LOGIN_REQUIRED", "the source refused the request (HTTP 403)")
            }

            in SERVER_ERRORS, HTTP_TIMEOUT, HTTP_TOO_EARLY -> {
                status(Code.UNAVAILABLE, "SOURCE_DOWN", "the source answered HTTP $code")
            }

            // Any other answer is the site turning this request down: asking again gets the
            // same one. A reason also keeps callers from reading it as this service's failure.
            else -> {
                unsupported("the source answered HTTP $code")
            }
        }

    /** A short, bounded outcome label for [status]: [WEBVIEW_UNAVAILABLE], its ErrorInfo reason, else its code name. */
    fun outcome(status: StatusException): String {
        val info =
            StatusProto
                .fromThrowable(status)
                ?.detailsList
                ?.firstOrNull { it.`is`(ErrorInfo::class.java) }
                ?.unpack(ErrorInfo::class.java)
        return info?.metadataMap?.get(DETAIL)?.takeIf { it == WEBVIEW_UNAVAILABLE } ?: info?.reason ?: status.status.code.name
    }

    /**
     * The source needs the browser service, which is configured but can't be reached. It's a
     * SOURCE_DOWN to the contract (no ErrorReason of its own), told apart by the ErrorInfo
     * metadata `detail` = [WEBVIEW_UNAVAILABLE], which [outcome] and health checks report.
     */
    fun webViewUnavailable(cause: String): StatusException =
        status(
            Code.UNAVAILABLE,
            "SOURCE_DOWN",
            "the browser service for WebView sources is unreachable ($cause)",
            metadata = mapOf(DETAIL to WEBVIEW_UNAVAILABLE),
        )

    /**
     * The browser service was replaced, turned on or turned off while the source's call needed
     * it. To the contract it's [webViewUnavailable]: the browser wasn't there for this call,
     * which says nothing about the next one, so callers should try again.
     */
    fun webViewChanged(): StatusException =
        status(
            Code.UNAVAILABLE,
            "SOURCE_DOWN",
            "the browser service for WebView sources was changed or turned on or off during the call; try again",
            metadata = mapOf(DETAIL to WEBVIEW_UNAVAILABLE),
        )

    /**
     * The site's error answer behind a failed call, or null when the call didn't fail on one.
     * The status an extension reports counts first, else that of the last answer that arrived.
     */
    fun refusal(
        error: Throwable,
        answer: LastAnswer,
    ): Refusal? {
        val cause = rootCause(error)
        if (cause is HttpException) return answer.refusal(cause.code)
        val last = answer.status?.let(answer::refusal)
        if (cause !is ChallengeException) return last
        val challenge = last ?: answer.refusal(HTTP_FORBIDDEN) ?: answer.refusal(HTTP_UNAVAILABLE)
        return challenge?.let { it.copy(remark = it.remark ?: "a challenge that wasn't passed") }
    }

    /**
     * The site's own answer (an [HttpException] or a [ChallengeException]) that [error] comes
     * from, or null. No browser outage explains such a failure.
     */
    fun siteAnswer(error: Throwable): Throwable? = rootCause(error).takeIf { it is HttpException || it is ChallengeException }

    /** Whether [error] is the network failing on the way to the site, or dropping the connection. */
    fun transportFailed(error: Throwable): Boolean = callTimedOut(error) || isNetworkFailure(rootCause(error))

    private fun isNetworkFailure(cause: Throwable): Boolean =
        when (cause) {
            is SocketException, is UnknownHostException, is InterruptedIOException, is SSLException -> true
            is EOFException, is ProtocolException, is StreamResetException, is ConnectionShutdownException -> true
            else -> false
        }

    // A call out of time breaks off in whatever it was doing, and OkHttp keeps that ("Socket
    // closed", "Canceled") as the cause of its own "timeout". It does the same to whatever is
    // thrown after the time ran out: the site's answer or an extension's own error says more.
    private fun callTimedOut(error: Throwable): Boolean {
        val cause = rootCause(error)
        val brokenOff = isNetworkFailure(cause) || (cause.javaClass == IOException::class.java && cause.message == CANCELED)
        return brokenOff &&
            generateSequence(error) { current -> current.cause?.takeIf { it !== current } }
                .any { it is InterruptedIOException && it.message == CALL_TIMEOUT }
    }

    /**
     * The call ran out of time behind another one for the same title, so the source was never
     * asked. ABORTED, without a reason: trying again is right, and it says nothing about the source.
     */
    fun titleBusy(): StatusException = status(Code.ABORTED, null, "another call for this title is still running")

    /** Whether [status] is [titleBusy], or a page that waited too long for memory. */
    fun isTitleBusy(status: StatusException): Boolean = status.status.code == Status.Code.ABORTED

    /**
     * Whether [error] already says what's wrong with the request: a status of our own, a picture, something
     * the service doesn't have, or a rejected argument. Only a plain IllegalArgumentException counts, as its subclasses are
     * mostly parse failures, of a page or of what a WebView didn't give. Nor does an
     * [UnreadableAnswer] answer, for the same reason.
     */
    fun alreadyDefinite(
        error: Throwable,
        extension: String = "",
    ): Boolean =
        error is StatusException ||
            rootCause(error) is ImageException ||
            MissingInService.find(error, extension) != null ||
            (rootCause(error).javaClass == IllegalArgumentException::class.java && UnreadableAnswer.cause(error) == null)

    fun notFound(message: String): StatusException = status(Code.NOT_FOUND, "NOT_FOUND", message)

    fun unsupported(message: String): StatusException = status(Code.UNIMPLEMENTED, "UNSUPPORTED", message)

    /**
     * The source's WebView was refused. [sourceUnknown] adds the [DETAIL] that tells the
     * refusal for want of a source apart from the one for want of a browser.
     */
    fun webViewRefused(
        message: String,
        sourceUnknown: Boolean,
    ): StatusException =
        status(
            Code.UNIMPLEMENTED,
            "UNSUPPORTED",
            message,
            metadata = if (sourceUnknown) mapOf(DETAIL to WEBVIEW_SOURCE_UNKNOWN) else emptyMap(),
        )

    private fun status(
        code: Code,
        reason: String?,
        message: String,
        retryAfterSeconds: Long? = null,
        metadata: Map<String, String> = emptyMap(),
    ): StatusException {
        val builder =
            com.google.rpc.Status
                .newBuilder()
                .setCode(code.number)
                .setMessage(message)
        if (reason != null) {
            builder.addDetails(
                Any.pack(
                    ErrorInfo
                        .newBuilder()
                        .setReason(reason)
                        .setDomain(DOMAIN)
                        .putAllMetadata(metadata)
                        .build(),
                ),
            )
        }
        if (retryAfterSeconds != null) {
            builder.addDetails(Any.pack(RetryInfo.newBuilder().setRetryDelay(Duration.newBuilder().setSeconds(retryAfterSeconds)).build()))
        }
        return StatusProto.toStatusException(builder.build())
    }

    private fun rootCause(error: Throwable): Throwable {
        var current = error
        while (true) {
            if (current is HttpException || current is ChallengeException || current is ImageException) return current
            val next = current.cause ?: return current
            if (next === current) return current
            current = next
        }
    }

    /** The message OkHttp gives a call that was cancelled. */
    private const val CANCELED = "Canceled"

    /** The message OkHttp gives a call that ran out of time. */
    private const val CALL_TIMEOUT = "timeout"
    private const val FIRST_ERROR = 400
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_FORBIDDEN = 403
    private const val HTTP_NOT_FOUND = 404
    private const val HTTP_TIMEOUT = 408
    private const val HTTP_GONE = 410
    private const val HTTP_TOO_EARLY = 425
    private const val HTTP_TOO_MANY = 429
    private const val HTTP_UNAVAILABLE = 503
    private val SERVER_ERRORS = 500..599
}
