// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import org.slf4j.LoggerFactory
import panelarr.mihonsource.network.Refusal
import java.time.Duration

/**
 * Logs the site's answer behind a failed source call, one line at first and then, for the same
 * source, operation, host and status, at most one every [window] with the number left out.
 */
internal class RefusalLog(
    private val window: Duration = Duration.ofMinutes(WINDOW_MINUTES),
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private data class Key(
        val sourceId: Long,
        val operation: String,
        val host: String,
        val status: Int,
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
    ) {
        val key = Key(sourceId, operation, refusal.host, refusal.status)
        val now = nanoTime()
        val before = seen[key]
        if (before != null && now - before.loggedAt < window.toNanos()) {
            before.left++
            return
        }
        seen[key] = Seen(now)
        val headers = refusal.headers.joinToString("; ") { (name, value) -> "$name: $value" }
        log.warn(
            "Source {} {}: {} {}{} answered HTTP {}{}{}{}",
            sourceId,
            operation,
            refusal.method,
            refusal.host,
            refusal.path,
            refusal.status,
            if (headers.isEmpty()) "" else " ($headers)",
            refusal.remark?.let { "; $it" }.orEmpty(),
            before
                ?.left
                ?.takeIf { it > 0 }
                ?.let { "; $it more like it since the last such line" }
                .orEmpty(),
        )
    }

    private companion object {
        const val WINDOW_MINUTES = 5L
        const val CAPACITY = 500
    }
}
