// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.test.Test
import kotlin.test.assertEquals

class LogPathTest {
    private fun logged(path: String) = LogPath.of("http://site.test$path".toHttpUrl())

    @Test
    fun `names, numbers and slugs stay`() {
        for (path in listOf(
            "/",
            "/api/v2/chapters/12345/pages",
            "/title/the-one-where-nothing-happens-2/chapter-10.5/",
            "/api/getChapterImages",
            "/en/read/Some_Long_Title_Of_A_Series_vol12",
        )) {
            assertEquals(path, logged(path))
        }
    }

    @Test
    fun `segments that look like tokens are masked`() {
        for (token in listOf(
            "q7Xk2mPz9RtW4vLn8sYd",
            "3f2b8c1a-9d4e-4f6a-8b2c-1e5d7a9c0b3f",
            "deadbeef12345678deadbeef",
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.dQw4w9WgXcQ",
            "qwhzkfjdnsmzpqowieurtyals",
            "1234567890123456789",
            "a-".repeat(41),
        )) {
            assertEquals("/img/*/1.png", logged("/img/$token/1.png"), token)
        }
    }

    @Test
    fun `anything smuggled into a segment is masked, however short`() {
        for (segment in listOf("page;jsessionid=abc", "k=v", "a%3Fkey%3Dv", "https%3A%2F%2Fu%3Ap%40host", "me@host", "a%2Fb", "x&y")) {
            assertEquals("/img/*", logged("/img/$segment"), segment)
        }
    }

    @Test
    fun `a long path is cut, after masking`() {
        val path = logged("/word".repeat(100))
        assertEquals("/word".repeat(40) + "...", path)
        val token = "q7Xk2mPz9RtW4vLn8sYd"
        assertEquals("/word".repeat(39) + "/*/a", logged("/word".repeat(39) + "/$token/a"))
    }
}
