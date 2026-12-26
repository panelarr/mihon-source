// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

/**
 * A solver returns the DOM of its browser, not the bytes the site sent. For a JSON or plain
 * text answer that is the browser's own viewer page, with the body escaped in a `<pre>`.
 *
 * Only the exact markup of those viewers counts (Chromium's, as FlareSolverr returns it, and
 * Firefox's, as Byparr does), so a site's own page with a `<pre>` is left alone. The solver's
 * headers can't tell them apart: FlareSolverr sends none, and Byparr's can be the challenge's.
 */
internal object BrowserViewer {
    private val OPENING =
        Regex(
            // Chromium: JSON has a bare <pre>, other text types a styled one.
            """<html><head><meta name="color-scheme" content="light dark">(?:<meta charset="utf-8">)?</head>""" +
                """<body><pre(?: style="word-wrap: break-word; white-space: pre-wrap;")?>""" +
                // Firefox.
                """|(?:<html>)?<head><link rel="stylesheet" href="resource://content-accessible/plaintext.css">""" +
                """</head><body><pre>""",
        )
    private val CLOSING = Regex("""</pre>(?:<div class="json-formatter-container"></div>)?</body>(?:</html>)?""")
    private val NO_BREAK_SPACE = Char(0xA0).toString()

    /** The body inside [html] when it is a viewer page, else null. */
    fun rawText(html: String): String? {
        val start =
            OPENING
                .matchAt(html, 0)
                ?.range
                ?.last
                ?.plus(1) ?: return null
        val end = html.lastIndexOf("</pre>")
        if (end < start || !CLOSING.matches(html.substring(end))) return null
        val escaped = html.substring(start, end)
        // The browser escapes every "<" of a text body, so markup here means it isn't one.
        if ('<' in escaped) return null
        // What HTML serialization escapes in text. "&amp;" goes last, so it isn't decoded twice.
        return escaped
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", NO_BREAK_SPACE)
            .replace("&amp;", "&")
    }
}
