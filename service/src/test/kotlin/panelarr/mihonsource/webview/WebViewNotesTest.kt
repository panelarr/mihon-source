// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlin.test.Test
import kotlin.test.assertEquals

class WebViewNotesTest {
    @Test
    fun `a note stored late doesn't replace a newer one`() {
        lateinit var notes: WebViewNotes
        var time = 0L
        notes =
            WebViewNotes {
                val read = ++time
                // Between the first note's reading of the clock and its storing, a second one is recorded.
                if (read == 1L) notes.record(SOURCE, "newer")
                read
            }
        notes.record(SOURCE, "older")
        assertEquals("newer", notes.since(SOURCE, 2))
    }

    private companion object {
        const val SOURCE = 1L
    }
}
