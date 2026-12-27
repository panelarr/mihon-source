// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import java.time.Instant

/** What source calls and checks need to know about the optional browser service, which can change at any time. */
interface BrowserState {
    /** Whether a browser is configured now. It may still be unreachable. */
    val configured: Boolean

    /** When the browser was last replaced, turned on or turned off at runtime; null when it's the one from the start. */
    val changedAt: Instant?

    /** Whether that happened at or after a `System.nanoTime` instant. */
    fun changedSince(nanos: Long): Boolean

    /** A browser that is there, or isn't, for as long as the service runs. */
    class Fixed(
        override val configured: Boolean,
    ) : BrowserState {
        override val changedAt: Instant? = null

        override fun changedSince(nanos: Long): Boolean = false
    }
}
