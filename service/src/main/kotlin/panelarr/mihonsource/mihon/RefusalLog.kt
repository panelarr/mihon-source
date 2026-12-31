// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import eu.kanade.tachiyomi.network.HttpException
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import panelarr.mihonsource.network.Refusal
import java.time.Duration

/**
 * Logs sites' error answers to source calls: the one a call failed on as a warning, others worth
 * a note at a lower level. One line at first and then, for the same source, operation, host,
 * status and level, at most one every [window] with the number left out.
 */
internal class RefusalLog(
    private val window: Duration = Duration.ofMinutes(WINDOW_MINUTES),
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private data class Key(
        val sourceId: Long,
        val operation: String,
        /** Null when the answer wasn't seen. */
        val host: String?,
        /** Null when the answer wasn't seen and its status isn't known either. */
        val status: Int?,
        /** A note mustn't keep the warning of a later failure out of the log. */
        val level: Level,
    )

    private class Seen(
        var loggedAt: Long,
        var left: Int = 0,
    )

    private val log = LoggerFactory.getLogger(RefusalLog::class.java)
    private val seen = RecentMap<Key, Seen>(CAPACITY)

    @Synchronized
    fun report(
        sourceId: Long,
        operation: String,
        refusal: Refusal,
        level: Level = Level.WARN,
    ) {
        val more = due(Key(sourceId, operation, refusal.host, refusal.status, level)) ?: return
        val headers = refusal.headers.joinToString("; ") { (name, value) -> "$name: $value" }
        log.atLevel(level).log(
            "Source {} {}: {} {}{} answered HTTP {}{}{}{}",
            sourceId,
            operation,
            refusal.method,
            refusal.host,
            refusal.path,
            refusal.status,
            if (headers.isEmpty()) "" else " ($headers)",
            refusal.remark?.let { "; $it" }.orEmpty(),
            more,
        )
    }

    /**
     * A call that failed on a site's refusal ([SourceErrors.siteAnswer]) whose answer the
     * service didn't see: the extension used a client of its own, set its own event listener
     * on the source's, or made the request on its own thread.
     */
    @Synchronized
    fun unseen(
        sourceId: Long,
        operation: String,
        answer: Throwable,
    ) {
        val status = (answer as? HttpException)?.code
        if (status != null && status < FIRST_ERROR) return
        // A challenge is one of two statuses, and which one isn't told.
        val what = status?.let { "HTTP $it" } ?: "a challenge (HTTP 403 or 503)"
        val more = due(Key(sourceId, operation, null, status, Level.WARN)) ?: return
        log.warn("Source {} {}: failed with {}, but the answer itself wasn't seen{}", sourceId, operation, what, more)
    }

    /** Null when a line for [key] is to be left out, else what it says of those left out before. */
    private fun due(key: Key): String? {
        val now = nanoTime()
        val before = seen[key]
        if (before != null && now - before.loggedAt < window.toNanos()) {
            before.left++
            return null
        }
        seen[key] = Seen(now)
        return before
            ?.left
            ?.takeIf { it > 0 }
            ?.let { "; $it more like it since the last such line" }
            .orEmpty()
    }

    private companion object {
        const val WINDOW_MINUTES = 5L
        const val CAPACITY = 500
        const val FIRST_ERROR = 400
    }
}
