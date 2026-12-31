// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import io.grpc.StatusException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import okhttp3.Response
import org.slf4j.event.Level
import panelarr.mihonsource.compat.ImageJob
import panelarr.mihonsource.compat.ImageWork
import panelarr.mihonsource.compat.SourceCaller
import panelarr.mihonsource.extension.ExtensionManager
import panelarr.mihonsource.extension.ExtensionRecord
import panelarr.mihonsource.metrics.Metrics
import panelarr.mihonsource.network.LastAnswer
import panelarr.mihonsource.network.Refusal
import panelarr.source.v1.ContentRating
import panelarr.source.v1.SourceCapability
import panelarr.source.v1.SourceHealthStatus
import panelarr.source.v1.source
import panelarr.source.v1.sourceHealth
import java.time.Duration
import java.time.Instant
import panelarr.source.v1.Source as ProtoSource

/** Looks up loaded Mihon sources and runs calls into them with a timeout and error mapping. */
class MihonSources(
    private val extensions: ExtensionManager,
    private val metrics: Metrics? = null,
    private val callTimeout: Duration = Duration.ofMinutes(2),
    private val browser: BrowserState = BrowserState.Fixed(configured = false),
) {
    /** Last health check per source, set once health checking is wired up. */
    @Volatile
    var healthOf: (Long) -> SourceHealthService.Health? = { null }

    /**
     * Why a source's WebView couldn't reach the browser service at or after a `System.nanoTime`
     * instant, or null. Such failures become `WEBVIEW_UNAVAILABLE`.
     */
    @Volatile
    var webViewOutage: (sourceId: Long, sinceNanos: Long) -> String? = { _, _ -> null }

    /**
     * Why a source's WebView was refused at or after a `System.nanoTime` instant though there
     * is a browser, or null: nobody could tell which source the view worked for. Asking again
     * gets the same answer.
     */
    @Volatile
    var webViewRefusal: (sourceId: Long, sinceNanos: Long) -> String? = { _, _ -> null }

    /**
     * Says so when a source's WebView was refused at or after a `System.nanoTime` instant as
     * no browser was configured, else null. Asking again gets the same answer until one is.
     */
    @Volatile
    var webViewMissing: (sourceId: Long, sinceNanos: Long) -> String? = { _, _ -> null }

    /** Whether scheduled checks are on for a source, set once health checking is wired up. */
    @Volatile
    var checksEnabled: (Long) -> Boolean = { true }

    private val refusals = RefusalLog()

    /** One [mangaUpdate] at a time per source and title key. */
    internal val titleCalls = KeyedMutex<Pair<Long, String>>()

    fun all(): List<MihonSource> =
        extensions.sources().filterIsInstance<MihonSource>().sortedWith(
            compareBy({
                it.name.lowercase()
            }, { it.lang }),
        )

    fun get(id: String): MihonSource {
        val parsed = id.trim().toLongOrNull() ?: throw IllegalArgumentException("invalid source id '$id'")
        return all().firstOrNull { it.id == parsed } ?: throw SourceErrors.notFound("source '$id' not found")
    }

    /** Runs [block] against the source off the request thread, mapping failures to statuses. */
    suspend fun <T> call(
        source: MihonSource,
        operation: String,
        block: suspend (MihonSource) -> T,
    ): T {
        val started = System.nanoTime()
        val answer = LastAnswer()
        val images = ImageJob(source.id)
        images.begin()
        // The answer the warning about a failed call was for.
        var warned: Refusal? = null
        try {
            // Marked as this source's work, so the WebViews and CookieManager it uses are the source's own.
            val result =
                withContext(Dispatchers.IO + SourceCaller.element(source.id) + answer.element() + ImageWork(images).element()) {
                    withTimeout(callTimeout.toMillis()) {
                        val call = coroutineContext.job
                        images.isCancelled = { call.isCancelled }
                        block(source)
                    }
                }
            metrics?.sourceCall(source.id, operation, OK, Duration.ofNanos(System.nanoTime() - started))
            return result
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            if (e is VirtualMachineError && e !is OutOfMemoryError && e !is StackOverflowError) throw e
            // The caller was cancelled (not a call timeout): that isn't the source's failure.
            currentCoroutineContext().ensureActive()
            // One load of an extension: what's known of its classes holds until it's updated.
            val extension = "${source.extension.pkgName}:${source.extension.versionCode}"
            val status =
                webViewFailure(source.id, started, e, extension)
                    ?: SourceErrors.toStatus(e, source.id, answer.kind, answer.status, extension) { answer.refusal(it)?.retryAfterSeconds }
            // A call that never reached the source wasn't failed by any answer.
            if (!SourceErrors.isTitleBusy(status)) warned = warn(source.id, operation, e, answer)
            metrics?.sourceCall(source.id, operation, SourceErrors.outcome(status), Duration.ofNanos(System.nanoTime() - started))
            throw status
        } finally {
            // A request that outlives the call keeps the job, which mustn't keep the call.
            val cancelled = images.isCancelled()
            images.isCancelled = { cancelled }
            images.end()
            // However the call ended: what it got over, or didn't fail on, is still worth a note.
            val told = warned?.let { it.host to it.status }
            answer
                .end()
                .filterNot { it.host to it.status == told }
                .forEach { refusals.report(source.id, operation, it, Level.INFO) }
        }
    }

    /** Logs the refusal a call failed on, if it did, and returns the answer when that was seen. */
    private fun warn(
        sourceId: Long,
        operation: String,
        error: Throwable,
        answer: LastAnswer,
    ): Refusal? {
        val refusal = SourceErrors.refusal(error, answer)
        if (refusal != null) {
            refusals.report(sourceId, operation, refusal)
        } else {
            SourceErrors.siteAnswer(error)?.let { refusals.unseen(sourceId, operation, it) }
        }
        return refusal
    }

    /**
     * A [call] for a title's details or chapters. Extensions may refuse to work on one title
     * twice at once, so calls for one title of one source wait for each other; the wait counts
     * towards the call's time limit, and running out of it there is [SourceErrors.titleBusy].
     * Every `getMangaUpdate` goes through here.
     */
    suspend fun mangaUpdate(
        source: MihonSource,
        operation: String,
        manga: SManga,
        fetchDetails: Boolean = false,
        fetchChapters: Boolean = false,
    ): SMangaUpdate =
        call(source, operation) { mihon ->
            var waiting = true
            try {
                titleCalls.withLock(source.id to manga.url) {
                    waiting = false
                    mihon.source.getMangaUpdate(manga, emptyList(), fetchDetails, fetchChapters)
                }
            } catch (e: TimeoutCancellationException) {
                if (waiting) throw SourceErrors.titleBusy()
                throw e
            }
        }

    /**
     * The status of a call that failed because of its WebView, or null. Extensions wrap or
     * replace what their WebView reported, so this goes by what was noted during the call. It's
     * noted per source and may be another call's: a failure the site itself answered with is
     * never explained by it.
     *
     * A refusal also leaves alone what may well succeed next time or already has its answer. A
     * wait the extension gave up on is most likely for the view it never got, but when the
     * whole call runs out of time, a slow site can't be ruled out.
     *
     * When the browser was changed, turned on or turned off during the call, that is why its
     * WebView didn't work, and the next call may well: it's retryable, unlike a missing browser.
     */
    private fun webViewFailure(
        sourceId: Long,
        started: Long,
        error: Throwable,
        extension: String,
    ): StatusException? {
        // A call that never reached the source has no WebView to blame either.
        if (SourceErrors.siteAnswer(error) != null || (error is StatusException && SourceErrors.isTitleBusy(error))) return null
        webViewOutage(sourceId, started)?.let {
            return if (browser.changedSince(started)) SourceErrors.webViewChanged() else SourceErrors.webViewUnavailable(it)
        }
        // Extensions also try a WebView they can do without: then the network failing is still the reason.
        if (SourceErrors.transportFailed(error) || SourceErrors.alreadyDefinite(error, extension)) return null
        // The extension's own withTimeout throws the same type, but before the call's time is up.
        if (error is TimeoutCancellationException && System.nanoTime() - started >= callTimeout.toNanos()) return null
        val missing = webViewMissing(sourceId, started)
        return when {
            missing == null -> webViewRefusal(sourceId, started)?.let { SourceErrors.webViewRefused(it, sourceUnknown = true) }
            browser.changedSince(started) -> SourceErrors.webViewChanged()
            else -> SourceErrors.webViewRefused(missing, sourceUnknown = false)
        }
    }

    fun toProto(source: MihonSource): ProtoSource =
        source {
            id = source.id.toString()
            name = source.name
            lang = source.lang
            contentRating = rating(source.extension)
            source.homeUrl?.let { homeUrl = it }
            if (extensions.icons.has(source.extension.pkgName)) iconUrl = "/v1/sources/${source.id}/icon"
            capabilities += capabilities(source)
            compatIds += Mapping.compatIds(source.id)
            val enabled = checksEnabled(source.id)
            if (!enabled) health = sourceHealth { checksDisabled = true }
            healthOf(source.id)?.takeUnless(::outdated)?.let { last ->
                health =
                    sourceHealth {
                        checksDisabled = !enabled
                        status =
                            if (last.ok) SourceHealthStatus.SOURCE_HEALTH_STATUS_OK else SourceHealthStatus.SOURCE_HEALTH_STATUS_FAILING
                        last.reason?.let { reason = it }
                        last.message?.let { message = it }
                        latency =
                            com.google.protobuf.Duration
                                .newBuilder()
                                .setSeconds(last.latencyMillis / MILLIS)
                                .setNanos(
                                    (
                                        (
                                            last.latencyMillis %
                                                MILLIS
                                        ) *
                                            NANOS_PER_MILLI
                                    ).toInt(),
                                ).build()
                        val at = Instant.parse(last.checkedAt)
                        checkedAt =
                            com.google.protobuf.Timestamp
                                .newBuilder()
                                .setSeconds(at.epochSecond)
                                .setNanos(at.nano)
                                .build()
                    }
            }
        }

    /** Whether a stored result is about the browser as it no longer is: missing then, or another one that was unreachable. */
    private fun outdated(health: SourceHealthService.Health): Boolean =
        when (health.reason) {
            SourceProber.NEEDS_WEBVIEW -> browser.configured
            SourceErrors.WEBVIEW_UNAVAILABLE -> browser.changedAt?.isAfter(Instant.parse(health.checkedAt)) ?: false
            else -> false
        }

    private fun capabilities(source: MihonSource): List<SourceCapability> =
        buildList {
            if (runCatching { source.supportsLatest }.getOrDefault(false)) add(SourceCapability.SOURCE_CAPABILITY_LATEST)
            if (source.source is CatalogueSource) add(SourceCapability.SOURCE_CAPABILITY_SEARCH)
            if (runCatching { source.source.getFilterList().isNotEmpty() }.getOrDefault(
                    false,
                )
            ) {
                add(SourceCapability.SOURCE_CAPABILITY_FILTERS)
            }
            if (source.resolvable) add(SourceCapability.SOURCE_CAPABILITY_RESOLVE_URL)
            if (source.configurable) add(SourceCapability.SOURCE_CAPABILITY_SETTINGS)
            // A need the service can't meet: with a browser configured, the source is like any other.
            if (source.needsWebView && !browser.configured) add(SourceCapability.SOURCE_CAPABILITY_NEEDS_WEBVIEW)
            if (rating(source.extension) == ContentRating.CONTENT_RATING_NSFW) add(SourceCapability.SOURCE_CAPABILITY_NSFW)
        }

    private fun rating(record: ExtensionRecord): ContentRating =
        when (record.contentWarning) {
            ExtensionRecord.ContentWarning.SAFE -> ContentRating.CONTENT_RATING_SAFE
            ExtensionRecord.ContentWarning.MIXED -> ContentRating.CONTENT_RATING_MIXED
            ExtensionRecord.ContentWarning.NSFW -> ContentRating.CONTENT_RATING_NSFW
            null -> if (record.nsfw) ContentRating.CONTENT_RATING_NSFW else ContentRating.CONTENT_RATING_SAFE
        }

    /** Opens an image: a page ref through the source's own image request, or a plain URL with its headers. */
    suspend fun openImage(
        source: MihonSource,
        ref: String,
        operation: String = "image",
    ): Response =
        call(source, operation) { mihon ->
            val http = mihon.source as? HttpSource ?: throw SourceErrors.unsupported("this source can't fetch images")
            val pageRef = Mapping.decodeRef(ref)
            if (pageRef == null) {
                val url = ref.trim()
                require(url.startsWith("http://") || url.startsWith("https://")) { "ref must be a page ref or an http(s) URL" }
                val request =
                    Request
                        .Builder()
                        .url(url)
                        .headers(http.headers)
                        .build()
                // Not on this thread: a page may wait there for memory, and cancelling has to reach it.
                http.client.newCall(request).awaitSuccess()
            } else {
                val page =
                    eu.kanade.tachiyomi.source.model
                        .Page(pageRef.i, pageRef.u, pageRef.iu)
                if (page.imageUrl == null) page.imageUrl = http.getImageUrl(page)
                http.getImage(page)
            }
        }

    private companion object {
        const val OK = "ok"
        const val MILLIS = 1000L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
