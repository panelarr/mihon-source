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
    private val trials = ClearanceTrials { 1 }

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
    fun `a user agent is kept with Cloudflare's cookie only, also from a late solve`() {
        val cookies = listOf("cf_clearance", "other").map { SolvedCookie(it, "x", url.host) }
        trials.keep(Solution(url.toString(), url.toString(), 200, "late agent", cookies, null, 0), url, jar)
        val bound = jar.all().filter { jar.agents.written(it).isNotEmpty() }
        assertEquals(listOf("cf_clearance"), bound.map { it.name })
    }

    @Test
    fun `a cookie set again after it ran out doesn't get its user agent`() {
        var time = 0L
        val jar = FileCookieJar(dir.resolve("expiring.json")) { time }
        val cookie = session("first").newBuilder().expiresAt(1000).build()
        jar.saveFromResponse(url, listOf(cookie))
        jar.agents.bind("1/${url.host}", "agent", listOf(cookie), since = 0)
        time = 2000
        jar.saveFromResponse(url, listOf(session("second")))
        assertNull(jar.agents.of("1/${url.host}"))
    }

    @Test
    fun `sources sharing a jar don't lose its login to overlapping rounds that didn't pass`() {
        for (firstEndsFirst in listOf(true, false)) {
            val other = ClearanceTrials { 2 }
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
        val other = ClearanceTrials { 3 }
        CookieClears.during { trials.round("first") }
        jar.erase()
        CookieClears.during {
            other.round("second")
            trials.end(url.host, passed = false)
            other.end(url.host, passed = false)
        }
        assertEquals(emptyList(), jar.all())
    }

    // Each `CookieClears.during` is a request: what it brings is as old as its start.

    private val login by lazy { session("login") }

    @Test
    fun `a login imported while a round runs stays when a later round replaces it and none passes`() {
        // Of one source, which shares a host's trial, and of two sharing a jar.
        for ((oneSource, olderEndsLast) in listOf(true to true, true to false, false to true, false to false)) {
            jar.clear()
            val older = ClearanceTrials { 4 }
            val younger = if (oneSource) older else ClearanceTrials { 5 }
            CookieClears.during {
                jar.replace(listOf(login))
                older.round("older")
                if (olderEndsLast) {
                    CookieClears.during {
                        younger.round("younger")
                        younger.end(url.host, passed = false)
                    }
                    older.end(url.host, passed = false)
                } else {
                    CookieClears.during {
                        younger.round("younger")
                        older.end(url.host, passed = false)
                        younger.end(url.host, passed = false)
                    }
                }
            }
            assertEquals("login", session(), "one source: $oneSource, older ends last: $olderEndsLast")
        }
    }

    @Test
    fun `the same login imported again during a round outlasts the next one`() {
        jar.replace(listOf(login))
        val other = ClearanceTrials { 6 }
        CookieClears.during { trials.round("first") }
        jar.replace(listOf(login))
        CookieClears.during {
            other.round("second")
            trials.end(url.host, passed = false)
            other.end(url.host, passed = false)
        }
        assertEquals("login", session())
    }

    @Test
    fun `an older solver cookie isn't put over a newer one from the site`() {
        val passing = trials.round("passing", "a.${url.host}")
        val failing = trials.round("failing", "b.${url.host}")
        trials.end(passing.host, passed = true)
        jar.saveFromResponse(url, listOf(session("renewed")))
        trials.round("failing again", failing.host)
        trials.end(failing.host, passed = false)
        trials.end(failing.host, passed = false)
        assertEquals("renewed", session())
    }

    @Test
    fun `a clearance from before a clear doesn't come back when it passed`() {
        jar
        val other = ClearanceTrials { 7 }
        CookieClears.during {
            trials.round("before")
            jar.erase()
            CookieClears.during {
                other.round("after")
                trials.end(url.host, passed = true)
                other.end(url.host, passed = false)
            }
        }
        assertEquals(emptyList(), jar.all())
    }

    @Test
    fun `a clearance replaced since the site renewed the cookie doesn't come back when it passed`() {
        val first = trials.round("first", "a.${url.host}")
        jar.saveFromResponse(url, listOf(session("renewed")))
        val second = trials.round("second", "b.${url.host}")
        trials.end(second.host, passed = false)
        trials.end(first.host, passed = true)
        assertEquals("renewed", session())
    }

    @Test
    fun `a clearance from before the site renewed the cookie doesn't replace one that arrived late`() {
        val first = trials.round("first", "a.${url.host}")
        jar.saveFromResponse(url, listOf(session("renewed")))
        val late = SolvedCookie("session", "late", ".${url.host}")
        trials.keep(Solution("$url", "$url", 200, null, listOf(late), null, 0), url, jar)
        val second = trials.round("failing", "b.${url.host}")
        trials.end(second.host, passed = false)
        trials.end(first.host, passed = true)
        assertEquals("late", session())
    }

    @Test
    fun `a solver's cookie that comes again after the site renewed it can pass`() {
        val first = trials.round("same", "a.${url.host}")
        jar.saveFromResponse(url, listOf(session("renewed")))
        val second = trials.round("same", "b.${url.host}")
        trials.end(first.host, passed = false)
        trials.end(second.host, passed = true)
        assertEquals("same", session())
    }

    @Test
    fun `a request from before a clear that ends last leaves the clearance that passed`() {
        jar
        CookieClears.during {
            val before = trials.round("before", "a.${url.host}")
            jar.erase()
            CookieClears.during {
                val passing = trials.round("passed", "b.${url.host}")
                val failing = trials.round("failed", "c.${url.host}")
                trials.end(passing.host, passed = true)
                trials.end(failing.host, passed = false)
            }
            trials.end(before.host, passed = false)
        }
        assertEquals("passed", session())
    }

    @Test
    fun `a clearance shared by requests from before and after a clear stays when it passed`() {
        jar
        CookieClears.during {
            jar.erase()
            CookieClears.during { trials.round("shared") }
            trials.round("shared")
            trials.end(url.host, passed = true)
            trials.end(url.host, passed = false)
        }
        assertEquals("shared", session())
    }

    @Test
    fun `rounds that are over leave nothing behind for later ones`() {
        trials.round("first")
        trials.end(url.host, passed = false)
        jar.removeIf { true }

        trials.round("second")
        trials.end(url.host, passed = false)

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
        assertEquals("agent solver", trials.agentFor(url.host, jar))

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
        assertNull(trials.agentFor(url.host, jar))
    }

    @Test
    fun `a cookie the site set meanwhile stays`() {
        begin("solver")
        jar.saveFromResponse(url, listOf(session("renewed")))
        trials.end(url.host, passed = false)
        assertEquals("renewed", session())
    }
}
