// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import mockwebserver3.RecordedRequest
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import panelarr.mihonsource.secret.SecretBox
import java.nio.file.Files
import java.util.Collections
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A clearance and the user agent it is bound to are kept together over a restart. */
class ClearanceRestartTest : SolverTestBase() {
    private val received = Collections.synchronizedList(mutableListOf<Pair<String?, String?>>())
    private val host get() = siteServer.url("/").host

    @BeforeTest
    fun guard() {
        solverMessage = DETECTED
        site = { request: RecordedRequest ->
            received += request.headers["Cookie"] to request.headers["User-Agent"]
            if (cleared(request)) ok("{}") else challenge()
        }
    }

    /** What a restarted service has: new networks over the same files. */
    private fun restarted(shared: String? = null): SourceNetworks {
        val store = FileIntegrationsStore(dir)
        store.putSolver(SolverSettings("s", "Solver", SolverSettings.Type.FLARESOLVERR, solverServer.url("/").toString()))
        store.putProfile(ProfileSettings(id = "p", name = "P", solverId = "s", sharedCookieJar = shared))
        store.assign(1, "p")
        store.assign(2, "p")
        return SourceNetworks(
            ProfileResolver(store, SecretBox.load(dir.resolve("secret.key"), null)),
            dir.resolve("cookies"),
            SolverClient(OkHttpClient()),
        )
    }

    private fun agentAfterRestart(shared: String? = null) = restarted(shared).forSource(1).userAgentFor(host)

    private val file get() = dir.resolve("cookies/1.json")

    @Test
    fun `a restart sends the same cookies and user agent without a new solve`() {
        assertEquals(200, call("/a").code)
        val before = received.last()
        assertEquals(200, call("/b", restarted().forSource(1)).code)
        assertEquals(before, received.last())
        assertEquals(SOLVER_AGENT, before.second)
        assertEquals(1, solved.size)
    }

    @Test
    fun `a user agent on trial isn't written`() {
        var onDisk: String? = null
        site = { request ->
            if (cleared(request)) onDisk = file.readText()
            if (cleared(request)) ok("{}") else challenge()
        }
        call("/a")
        assertFalse(SOLVER_AGENT in onDisk!!)
        assertTrue(SOLVER_AGENT in file.readText())
    }

    @Test
    fun `a clearance that didn't pass leaves no user agent`() {
        site = { challenge() }
        runCatching { call("/a") }
        assertEquals(UserAgents.DEFAULT, network.userAgentFor(host))
        assertEquals(UserAgents.DEFAULT, agentAfterRestart())
    }

    @Test
    fun `a failed round leaves the user agent of the clearance the source had`() {
        call("/a")
        site = { challenge() }
        runCatching { call("/b") }
        assertEquals(SOLVER_AGENT, network.userAgentFor(host))
        assertEquals(SOLVER_AGENT, agentAfterRestart())
    }

    @Test
    fun `a failed round in which the site removes its cookie leaves the user agent`() {
        call("/a")
        var asked = 0
        // The site asks again, and takes the cookies away when it refuses the solver's clearance.
        // Both are bound to the agent, so one that stayed would still carry it.
        site = { request ->
            when {
                request.url.encodedPath != "/b" -> {
                    if (cleared(request)) ok("{}") else challenge()
                }

                ++asked == 1 -> {
                    challenge()
                }

                else -> {
                    listOf("session", "clearance")
                        .fold(challenge().newBuilder()) { answer, name -> answer.addHeader("Set-Cookie", "$name=; Max-Age=0; Path=/") }
                        .build()
                }
            }
        }
        runCatching { call("/b") }
        assertEquals(SOLVER_AGENT, network.userAgentFor(host))
        assertEquals(SOLVER_AGENT, agentAfterRestart())
        val solves = solved.size
        assertEquals(200, call("/c", restarted().forSource(1)).code)
        assertEquals(solves, solved.size)
    }

    @Test
    fun `cookies cleared or imported while a round runs get no user agent`() {
        val imported =
            Cookie
                .Builder()
                .name("clearance")
                .value("imported")
                .domain(host)
                .build()
        val changes: List<(FileCookieJar) -> Unit> =
            listOf(
                { it.replace(listOf(imported)) },
                // Stored again by later work, so there is a cookie the agent could be bound to.
                { jar ->
                    jar.erase()
                    jar.merge(listOf(imported))
                },
            )
        for ((index, change) in changes.withIndex()) {
            site = { request ->
                if (cleared(request)) {
                    change(network.jar())
                    ok("{}")
                } else {
                    challenge()
                }
            }
            call("/$index")
            assertEquals(UserAgents.DEFAULT, network.userAgentFor(host), "change $index")
            assertEquals(UserAgents.DEFAULT, agentAfterRestart(), "change $index after a restart")
            network.jar().erase()
        }
    }

    @Test
    fun `the user agent goes with cleared, imported over and expired cookies`() {
        val url = siteServer.url("/")
        val clearance =
            Cookie
                .Builder()
                .name("clearance")
                .value("imported")
                .domain(url.host)
                .build()
        val expired =
            Cookie
                .Builder()
                .name("clearance")
                .value("yes")
                .domain(url.host)
                .expiresAt(1)
                .build()
        val removals: List<(FileCookieJar) -> Unit> =
            listOf(
                { it.erase() },
                { it.replace(listOf(clearance)) },
                // The solver's two cookies are both its clearance, as neither is Cloudflare's.
                { jar ->
                    jar.merge(
                        listOf(
                            expired,
                            Cookie
                                .Builder()
                                .name("session")
                                .value("x")
                                .domain(url.host)
                                .expiresAt(1)
                                .build(),
                        ),
                    )
                },
            )
        for ((index, remove) in removals.withIndex()) {
            call("/$index")
            remove(network.jar())
            // A cookie set again later doesn't get the old agent back.
            network.jar().merge(listOf(clearance))
            assertEquals(UserAgents.DEFAULT, network.userAgentFor(host), "removal $index")
            assertEquals(UserAgents.DEFAULT, agentAfterRestart(), "removal $index after a restart")
            network.jar().erase()
        }
    }

    @Test
    fun `a removed source takes its user agent out of a shared jar`() {
        val shared = restarted("family")
        call("/a", shared.forSource(1))
        assertEquals(SOLVER_AGENT, agentAfterRestart("family"))
        assertEquals(UserAgents.DEFAULT, restarted("family").forSource(2).userAgentFor(host))

        restarted("family").deleteCookies(1)
        assertEquals(UserAgents.DEFAULT, agentAfterRestart("family"))
        assertTrue(
            restarted("family")
                .forSource(1)
                .jar()
                .all()
                .isNotEmpty(),
        )
    }

    @Test
    fun `files of earlier versions and damaged ones are no error`() {
        val url = "https://catalog.test/".toHttpUrl()
        call("/a")
        val older = file.readText().replace(Regex(""",\s*"userAgents":\s*\{[^}]*}"""), "")
        assertFalse("userAgents" in older)
        file.writeText(older)
        assertEquals(UserAgents.DEFAULT, agentAfterRestart())
        assertEquals(
            2,
            restarted()
                .forSource(1)
                .jar()
                .all()
                .size,
        )

        file.writeText("[{")
        assertEquals(UserAgents.DEFAULT, agentAfterRestart())
        assertNull(
            restarted()
                .forSource(1)
                .jar()
                .get(url)
                .firstOrNull(),
        )
        assertTrue(Files.list(file.parent).use { files -> files.anyMatch { "corrupt" in it.fileName.toString() } })
    }
}
