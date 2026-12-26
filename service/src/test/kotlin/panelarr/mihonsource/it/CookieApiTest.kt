// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.it

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import panelarr.mihon.v1.CookieFormat
import panelarr.mihon.v1.CookieSkipReason
import panelarr.mihon.v1.ImportSourceCookiesResponse
import panelarr.mihon.v1.assignProfileRequest
import panelarr.mihon.v1.clearSourceCookiesRequest
import panelarr.mihon.v1.importSourceCookiesRequest
import panelarr.mihon.v1.listSourceCookiesRequest
import panelarr.mihon.v1.networkProfile
import panelarr.mihon.v1.putProfileRequest
import panelarr.mihonsource.config.AppConfig
import panelarr.mihonsource.fixtures.FakeSite
import panelarr.mihonsource.fixtures.TestExtensions
import panelarr.source.v1.listSourcesRequest
import panelarr.source.v1.popularRequest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Listing, importing and clearing a source's cookies. Every value contains "s3cret". */
class CookieApiTest {
    @TempDir
    lateinit var dir: Path

    private lateinit var site: FakeSite
    private lateinit var service: TestService
    private lateinit var en: String
    private lateinit var fr: String
    private lateinit var host: String
    private val logs = ListAppender<ILoggingEvent>()
    private val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
    private var level: Level? = null

    @BeforeEach
    fun start() {
        level = root.level
        root.level = Level.DEBUG
        logs.start()
        root.addAppender(logs)
        site = FakeSite()
        System.setProperty("panelarr.testext.baseUrl", site.baseUrl)
        host = site.server.hostName
        service = TestService(dir.resolve("data"), cacheTtls = AppConfig.DEFAULT_CACHE_TTLS)
        service.install(TestExtensions.lib16)
        val sources = runBlocking { service.sources.listSources(listSourcesRequest {}) }.sourcesList
        en = sources.single { it.lang == "en" }.id
        fr = sources.single { it.lang == "fr" }.id
    }

    @AfterEach
    fun stop() {
        root.detachAppender(logs)
        root.level = level
        service.close()
        site.close()
        System.clearProperty("panelarr.testext.baseUrl")
    }

    private fun import(
        source: String,
        text: String,
        format: CookieFormat = CookieFormat.COOKIE_FORMAT_HEADER,
        url: String = "",
    ): ImportSourceCookiesResponse =
        runBlocking {
            service.integrations.importSourceCookies(
                importSourceCookiesRequest {
                    sourceId = source
                    this.format = format
                    this.text = text
                    this.url = url
                },
            )
        }

    private fun list(source: String) =
        runBlocking { service.integrations.listSourceCookies(listSourceCookiesRequest { sourceId = source }) }

    private fun names(source: String) = list(source).cookiesList.map { it.name }

    private fun clear(
        source: String,
        domain: String = "",
    ) = runBlocking {
        service.integrations.clearSourceCookies(
            clearSourceCookiesRequest {
                sourceId = source
                this.domain = domain
            },
        )
    }

    private fun popular(source: String) =
        runBlocking {
            service.sources.popular(
                popularRequest {
                    sourceId = source
                    page = 1
                },
            )
        }

    private fun sentCookies() = site.requestsTo("/api/popular").last().headers["Cookie"]

    @Test
    fun `imported cookies are listed without values and sent by the source, until cleared`() {
        popular(en)
        val imported = import(en, "session=s3cret-1; theme=s3cret-2")
        assertEquals(2, imported.imported)
        assertEquals(listOf("session", "theme"), names(en))
        assertFalse("s3cret" in imported.toString() + list(en))
        val listed = list(en).cookiesList.first()
        assertTrue(listed.hostOnly && !listed.hasExpiresAt())
        assertEquals(host, listed.domain)

        // The cached result went with the old cookies.
        popular(en)
        assertEquals(2, site.requestsTo("/api/popular").size)
        assertEquals("session=s3cret-1; theme=s3cret-2", sentCookies())
        // The other source of the extension has a jar of its own.
        popular(fr)
        assertEquals(null, sentCookies())

        import(fr, "kept=s3cret-3")
        assertEquals(2, clear(en).removed)
        assertEquals(emptyList(), names(en))
        assertEquals(listOf("kept"), names(fr))
        popular(en)
        assertEquals(null, sentCookies())
    }

    @Test
    fun `each format is imported, with the skipped entries counted by reason`() {
        val netscape =
            listOf(host, "FALSE", "/", "FALSE", "0", "txt", "s3cret-1").joinToString("\t") + "\n" +
                listOf(".other.example", "TRUE", "/", "FALSE", "0", "foreign", "s3cret-2").joinToString("\t") + "\n" +
                "s3cret-3\n"
        val first = import(en, netscape, CookieFormat.COOKIE_FORMAT_NETSCAPE)
        assertEquals(1, first.imported)
        assertEquals(
            mapOf(CookieSkipReason.COOKIE_SKIP_REASON_INVALID to 1, CookieSkipReason.COOKIE_SKIP_REASON_OTHER_SITE to 1),
            first.skippedCountsList.associate { it.reason to it.count },
        )
        assertEquals(listOf(2 to "foreign", 3 to ""), first.skippedList.map { it.position to it.name })

        val json = """[{"name": "json", "value": "s3cret-4", "domain": "$host"},
            {"name": "old", "value": "s3cret-5", "domain": "$host", "expirationDate": 1}]"""
        val second = import(en, json, CookieFormat.COOKIE_FORMAT_JSON)
        assertEquals(1, second.imported)
        assertEquals(CookieSkipReason.COOKIE_SKIP_REASON_EXPIRED, second.skippedList.single().reason)
        assertEquals(listOf("json", "txt"), names(en))
        assertFalse("s3cret" in first.toString() + second)
    }

    @Test
    fun `clearing one domain keeps the rest`() {
        import(en, "a=s3cret", url = site.baseUrl)
        assertEquals(0, clear(en, "other.example").removed)
        assertEquals(listOf("a"), names(en))
        assertEquals(1, clear(en, ".${host.uppercase()}").removed)
        assertEquals(emptyList(), names(en))
    }

    @Test
    fun `a response that arrives after a clear doesn't bring cookies back`() {
        import(en, "session=s3cret-old")
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        site.override = { request ->
            if (request.url.encodedPath != "/api/popular") {
                null
            } else {
                asked.countDown()
                answer.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                MockResponse
                    .Builder()
                    .addHeader("Set-Cookie", "session=s3cret-renewed; Path=/")
                    .addHeader("Content-Type", "application/json")
                    .body("""{"items":[],"hasNext":false}""")
                    .build()
            }
        }
        runBlocking {
            val running = async(Dispatchers.IO) { popular(en) }
            assertTrue(asked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            clear(en)
            answer.countDown()
            running.await()
        }
        assertEquals(emptyList(), names(en))
        // Nor was its result cached, and the next request stores cookies again.
        popular(en)
        assertEquals(2, site.requestsTo("/api/popular").size)
        assertEquals(listOf("session"), names(en))
    }

    @Test
    fun `cached results are dropped even when the jar can't be written`() {
        import(en, "session=s3cret")
        popular(en)
        val file = Files.list(dir.resolve("data/cookies")).use { it.toList().single() }
        // A directory with something in it can't be replaced by the new file.
        Files.delete(file)
        Files.createDirectories(file.resolve("blocker"))

        assertFailsWith<StatusException> { clear(en) }
        popular(en)
        assertEquals(2, site.requestsTo("/api/popular").size)
        assertFailsWith<StatusException> { import(en, "session=s3cret-new") }
        popular(en)
        assertEquals(3, site.requestsTo("/api/popular").size)
    }

    @Test
    fun `a shared jar is named, as clearing it affects the other sources`() {
        runBlocking {
            service.integrations.putProfile(
                putProfileRequest {
                    profile =
                        networkProfile {
                            id = "shared"
                            name = "Shared"
                            sharedCookieJar = "family"
                        }
                },
            )
            listOf(en, fr).forEach { source ->
                service.integrations.assignProfile(
                    assignProfileRequest {
                        sourceId = source
                        profileId = "shared"
                    },
                )
            }
        }
        popular(fr)
        assertEquals("family", import(en, "a=s3cret").sharedCookieJar)
        assertEquals("family", list(fr).sharedCookieJar)
        assertEquals(listOf("a"), names(fr))
        // The other source's cached result went with the old cookies, as it does on a clear.
        popular(fr)
        popular(fr)
        assertEquals(2, site.requestsTo("/api/popular").size)
        assertEquals("family", clear(en).sharedCookieJar)
        assertEquals(emptyList(), names(fr))
        popular(fr)
        assertEquals(3, site.requestsTo("/api/popular").size)
    }

    @Test
    fun `a call made after a clear doesn't join one that started before it`() {
        val asked = Semaphore(0)
        val answer = CountDownLatch(1)
        site.override = { request ->
            if (request.url.encodedPath != "/api/popular") {
                null
            } else {
                asked.release()
                answer.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                MockResponse
                    .Builder()
                    .addHeader("Content-Type", "application/json")
                    .body("""{"items":[],"hasNext":false}""")
                    .build()
            }
        }
        runBlocking {
            val before = async(Dispatchers.IO) { popular(en) }
            assertTrue(asked.tryAcquire(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            clear(en)
            val after = async(Dispatchers.IO) { popular(en) }
            val askedAgain = asked.tryAcquire(TIMEOUT_SECONDS / 2, TimeUnit.SECONDS)
            answer.countDown()
            before.await()
            after.await()
            assertTrue(askedAgain, "the later call waited for the earlier one's result")
        }
    }

    @Test
    fun `unknown sources are not found`() {
        listOf<() -> Unit>({ list("1") }, { import("1", "a=s3cret") }, { clear("1") }).forEach { call ->
            assertEquals(Status.Code.NOT_FOUND, assertFailsWith<StatusException> { call() }.status.code)
        }
    }

    @Test
    fun `no error or log quotes what was sent`() {
        val calls =
            listOf<() -> Unit>(
                { import(en, "{\"value\": s3cret", CookieFormat.COOKIE_FORMAT_JSON) },
                { import(en, "a=s3cret", CookieFormat.COOKIE_FORMAT_UNSPECIFIED) },
                { import(en, "a=s3cret", url = "https://other.example/?t=s3cret") },
                { import(en, "a=s3cret", url = "s3cret") },
                { import(en, "a=" + "s3cret".repeat(200_000)) },
                { clear(en, "host/s3cret") },
            )
        calls.forEach { call ->
            val error = assertFailsWith<StatusException> { call() }
            assertEquals(Status.Code.INVALID_ARGUMENT, error.status.code)
            assertFalse("s3cret" in error.status.description.orEmpty())
        }
        val path = "/v1/admin/sources/$en/cookies"
        val imported = service.send("POST", "$path/import", """{"format": "COOKIE_FORMAT_HEADER", "text": "a=s3cret"}""")
        assertContains(imported.body(), "imported")
        val bodies =
            listOf(
                imported.body(),
                String(service.get(path).body()),
                service.send("POST", "$path/import", """{"text": "a=s3cret", """).body(),
                service.send("POST", "$path/import", """{"format": "s3cret", "text": 1}""").body(),
                service.send("DELETE", "$path?domain=$host", "").body(),
            )
        bodies.forEach { assertFalse("s3cret" in it, it) }
        assertContains(bodies.last(), "removed")

        val logged =
            logs.list.toList().joinToString("\n") { event ->
                event.formattedMessage + event.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty()
            }
        assertFalse("s3cret" in logged)
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
    }
}
