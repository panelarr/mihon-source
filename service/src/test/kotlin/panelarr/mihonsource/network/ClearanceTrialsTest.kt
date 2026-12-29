// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Requests that overlap share a host's clearance, whatever becomes of each of them. */
class ClearanceTrialsTest {
    @TempDir
    lateinit var dir: Path

    private val url = "https://catalog.test/".toHttpUrl()
    private val jar by lazy { FileCookieJar(dir.resolve("jar.json")).apply { saveFromResponse(url, listOf(session("own"))) } }
    private val trials = ClearanceTrials()

    private fun session(value: String) =
        Cookie
            .Builder()
            .name("session")
            .value(value)
            .domain(url.host)
            .build()

    private fun begin(value: String) =
        trials.begin(
            Solution(url.toString(), url.toString(), 200, "agent $value", listOf(SolvedCookie("session", value, url.host)), null, 0),
            url,
            jar,
        )

    private fun session() = jar.all().single().value

    @Test
    fun `a clearance stays while a request uses it, and for good once one got past`() {
        begin("solver")
        begin("solver")
        trials.end(url.host, passed = false)
        assertEquals("solver", session())
        trials.end(url.host, passed = true)
        assertEquals("solver", session())
        assertEquals("agent solver", trials.agentFor(url.host))

        // One that got past first isn't undone by another that didn't.
        begin("next")
        begin("next")
        trials.end(url.host, passed = true)
        trials.end(url.host, passed = false)
        assertEquals("next", session())
    }

    @Test
    fun `when no request got past, what the source had before any of them comes back`() {
        begin("first")
        begin("second")
        trials.end(url.host, passed = false)
        trials.end(url.host, passed = false)
        assertEquals("own", session())
        assertNull(trials.agentFor(url.host))
    }

    @Test
    fun `a cookie the site set meanwhile stays`() {
        begin("solver")
        jar.saveFromResponse(url, listOf(session("renewed")))
        trials.end(url.host, passed = false)
        assertEquals("renewed", session())
    }
}
