// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import com.google.protobuf.MessageLite
import io.grpc.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import panelarr.mihonsource.metrics.Metrics
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/**
 * A short-lived, size-bounded cache of source API results, so repeated and concurrent
 * identical calls don't each reach the site. Identical calls in flight at the same time
 * share one call; if its caller is cancelled, one of the others makes it again. A call
 * that fails, also with a cancellation of its own, fails for all who share it.
 * Errors aren't cached. Keys are the source, the operation and a hash of
 * the request; they hold no credentials or caller identity.
 *
 * A caller can bypass it (`Cache-Control: no-cache`, or `refresh` on requests that
 * have it, which callers leave out of the key); the fresh result then replaces the
 * cached one. Everything for a source is dropped when its settings, network profile or
 * extension change, or the browser service does.
 */
class ResultCache(
    private val ttls: Map<Kind, Duration>,
    private val maxBytes: Long,
    private val metrics: Metrics? = null,
    private val now: () -> Long = System::nanoTime,
) {
    /** How long results live depends on how fast they change at the source. */
    enum class Kind { LIST, DETAILS, PAGES, FILTERS }

    private class Entry(
        val value: MessageLite,
        val size: Int,
        val expiresAt: Long,
    )

    // Insertion-ordered for LRU eviction; guarded by `this`.
    private val entries = LinkedHashMap<String, Entry>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private var bytes = 0L
    private val inFlight = ConcurrentHashMap<String, Deferred<MessageLite>>()

    /** How often each source was invalidated, so a call that was running then doesn't store its result. */
    private val invalidations = ConcurrentHashMap<Long, Long>()

    @Suppress("UNCHECKED_CAST")
    suspend fun <T : MessageLite> get(
        sourceId: Long,
        operation: String,
        kind: Kind,
        request: MessageLite,
        refresh: Boolean = false,
        load: suspend () -> T,
    ): T {
        val ttl = ttls[kind]?.takeIf { !it.isZero && !it.isNegative } ?: return load()
        val key = "$sourceId:$operation:${digest(request)}"
        val bypass = refresh || BYPASS.get() == true
        val mine = CompletableDeferred<MessageLite>()
        while (!bypass) {
            // Looked up each time round: another caller may have loaded it in the meantime.
            lookup(key)?.let { cached ->
                metrics?.cache(operation, "hit")
                return cached as T
            }
            val running = inFlight.putIfAbsent(key, mine) ?: break
            metrics?.cache(operation, "shared")
            try {
                return running.await() as T
            } catch (e: OwnCancellation) {
                throw e.error
            } catch (_: CancellationException) {
                // Either this caller was cancelled, or the one that was loading: then load it here.
                currentCoroutineContext().ensureActive()
            }
        }
        metrics?.cache(operation, if (bypass) "bypass" else "miss")
        try {
            val seen = invalidations[sourceId]
            val value = load()
            store(sourceId, seen, key, value, ttl)
            mine.complete(value)
            return value
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            // Removed first: a caller that joined may take over, and mustn't find this one again.
            inFlight.remove(key, mine)
            // Those who joined take over from a cancelled caller, not from a load that cancelled itself.
            val own = e is CancellationException && currentCoroutineContext().isActive
            mine.completeExceptionally(if (own) OwnCancellation(e) else e)
            throw e
        } finally {
            inFlight.remove(key, mine)
        }
    }

    /** A load's own `CancellationException`, kept from reading as its caller's cancellation. */
    private class OwnCancellation(
        val error: CancellationException,
    ) : Exception()

    /** Drops everything cached for [sourceId]. */
    @Synchronized
    fun invalidate(sourceId: Long) {
        invalidations.merge(sourceId, 1, Long::plus)
        val prefix = "$sourceId:"
        // Later calls mustn't join one that started before.
        inFlight.keys.removeIf { it.startsWith(prefix) }
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val (key, entry) = iterator.next()
            if (key.startsWith(prefix)) {
                bytes -= entry.size
                iterator.remove()
            }
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        bytes = 0
    }

    @Synchronized
    private fun lookup(key: String): MessageLite? {
        val entry = entries[key] ?: return null
        if (now() >= entry.expiresAt) {
            entries.remove(key)
            bytes -= entry.size
            return null
        }
        return entry.value
    }

    @Synchronized
    private fun store(
        sourceId: Long,
        seen: Long?,
        key: String,
        value: MessageLite,
        ttl: Duration,
    ) {
        val size = value.serializedSize + key.length
        if (size > maxBytes || invalidations[sourceId] != seen) return
        entries.remove(key)?.let { bytes -= it.size }
        entries[key] = Entry(value, size, now() + ttl.toNanos())
        bytes += size
        val iterator = entries.entries.iterator()
        while (bytes > maxBytes && iterator.hasNext()) {
            bytes -= iterator.next().value.size
            iterator.remove()
        }
    }

    private fun digest(request: MessageLite): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(request.toByteArray())).take(DIGEST_CHARS)

    companion object {
        /** Set on the gRPC context for calls that asked to bypass the cache. */
        val BYPASS: Context.Key<Boolean> = Context.key("cache-bypass")
        private const val INITIAL_CAPACITY = 256
        private const val LOAD_FACTOR = 0.75f
        private const val DIGEST_CHARS = 32
    }
}
