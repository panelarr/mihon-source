// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import okhttp3.Cookie
import okhttp3.HttpUrl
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

    /** A round for [host] whose solver answered with a `session` cookie for the whole domain. */
    private fun ClearanceTrials.round(
        value: String,
        host: String = url.host,
    ): HttpUrl {
        val asked = "https://$host/".toHttpUrl()
        val cookie = SolvedCookie("session", value, ".${url.host}")
        begin(Solution(asked.toString(), asked.toString(), 200, "agent $value", listOf(cookie), null, 0), asked, jar)
        return asked
    }

    @Test
    fun `sources sharing a jar don't lose its login to overlapping rounds that didn't pass`() {
        for (firstEndsFirst in listOf(true, false)) {
            val other = ClearanceTrials()
            val ends = listOf(trials to trials.round("first"), other to other.round("second"))
            for ((source, asked) in if (firstEndsFirst) ends else ends.reversed()) source.end(asked.host, passed = false)
            assertEquals("own", session(), "first ends first: $firstEndsFirst")
        }
    }

    @Test
    fun `two hosts of a domain don't lose its login to overlapping rounds that didn't pass`() {
        for (firstEndsFirst in listOf(true, false)) {
            val ends = listOf(trials.round("first", "a.${url.host}"), trials.round("second", "b.${url.host}"))
            for (asked in if (firstEndsFirst) ends else ends.reversed()) trials.end(asked.host, passed = false)
            assertEquals("own", session(), "first ends first: $firstEndsFirst")
        }
    }

    @Test
    fun `a clearance that passed stays when an overlapping one for the domain didn't`() {
        for (passingEndsFirst in listOf(true, false)) {
            val passing = trials.round("passing $passingEndsFirst", "a.${url.host}")
            val failing = trials.round("failing", "b.${url.host}")
            val ends = listOf(passing to true, failing to false)
            for ((asked, passed) in if (passingEndsFirst) ends else ends.reversed()) trials.end(asked.host, passed)
            assertEquals("passing $passingEndsFirst", session())
        }
    }

    @Test
    fun `a clearance that arrived late isn't taken away by a round still running`() {
        val asked = trials.round("solver")
        val cookie = SolvedCookie("session", "late", ".${url.host}")
        trials.keep(Solution(asked.toString(), asked.toString(), 200, null, listOf(cookie), null, 0), asked, jar)
        trials.end(asked.host, passed = false)
        assertEquals("late", session())
    }

    @Test
    fun `a login cleared during overlapping rounds doesn't come back`() {
        jar
        val other = ClearanceTrials()
        CookieClears.during { trials.round("first") }
        jar.erase()
        CookieClears.during {
            other.round("second")
            trials.end(url.host, passed = false)
            other.end(url.host, passed = false)
        }
        assertEquals(emptyList(), jar.all())
    }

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
