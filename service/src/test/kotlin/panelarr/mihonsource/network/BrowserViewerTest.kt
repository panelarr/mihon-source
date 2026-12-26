// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The wrappers here are what FlareSolverr (Chromium) and Byparr (Firefox) return. */
class BrowserViewerTest {
    private fun chromiumJson(escaped: String) =
        """<html><head><meta name="color-scheme" content="light dark"><meta charset="utf-8"></head><body><pre>""" +
            """$escaped</pre><div class="json-formatter-container"></div></body></html>"""

    private fun chromiumText(escaped: String) =
        """<html><head><meta name="color-scheme" content="light dark"></head>""" +
            """<body><pre style="word-wrap: break-word; white-space: pre-wrap;">$escaped</pre></body></html>"""

    private fun firefox(escaped: String) =
        """<head><link rel="stylesheet" href="resource://content-accessible/plaintext.css"></head>""" +
            """<body><pre>$escaped</pre></body>"""

    @Test
    fun `takes the body out of each viewer, with entities decoded once`() {
        val escaped = """{"s":"&lt;/pre&gt; &amp; &amp;lt; [&nbsp;] ünï 漢字 😀"}"""
        val body = """{"s":"</pre> & &lt; [""" + Char(0xA0) + """] ünï 漢字 😀"}"""
        listOf(::chromiumJson, ::chromiumText, ::firefox).forEach { wrap ->
            assertEquals(body, BrowserViewer.rawText(wrap(escaped)))
        }
    }

    @Test
    fun `keeps the text's own line breaks`() {
        assertEquals("\nfirst\n  <x>\n", BrowserViewer.rawText(chromiumText("\nfirst\n  &lt;x&gt;\n")))
    }

    @Test
    fun `handles a large body`() {
        val escaped = (0 until 100_000).joinToString(",", "[", "]") { "\"漢字 &lt;&amp;&gt; $it\"" }
        val body = (0 until 100_000).joinToString(",", "[", "]") { "\"漢字 <&> $it\"" }
        assertEquals(body, BrowserViewer.rawText(chromiumJson(escaped)))
    }

    @Test
    fun `leaves real pages alone`() {
        listOf(
            """<html><head></head><body><pre>{"a":1}</pre></body></html>""",
            """<html><head><title>Paste</title></head><body><pre>{"a":1}</pre></body></html>""",
            """<pre>{"a":1}</pre>""",
            """<html><body><h1>Code</h1><pre>x</pre></body></html>""",
            // A viewer's opening or ending, with more page than a viewer has.
            chromiumJson("x</pre><p>more</p><pre>y"),
            chromiumText("<span>highlighted</span>"),
            firefox("x") + "<p>more</p>",
            "<p>before</p>" + firefox("x"),
            "",
        ).forEach { assertNull(BrowserViewer.rawText(it), it) }
    }
}
