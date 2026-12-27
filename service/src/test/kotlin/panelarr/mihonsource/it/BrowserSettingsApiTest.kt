// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.it

import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import panelarr.mihon.v1.BrowserAddressSource
import panelarr.mihon.v1.MihonClientsServiceGrpcKt.MihonClientsServiceCoroutineStub
import panelarr.mihon.v1.MihonIntegrationsServiceGrpcKt.MihonIntegrationsServiceCoroutineStub
import panelarr.mihon.v1.browserSetting
import panelarr.mihon.v1.createClientRequest
import panelarr.mihon.v1.getBrowserRequest
import panelarr.mihon.v1.setBrowserRequest
import panelarr.mihon.v1.testBrowserRequest
import panelarr.mihonsource.auth.Scopes
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.config.WebViewLimits
import panelarr.mihonsource.fixtures.FakeCdp
import panelarr.mihonsource.fixtures.TrickleServer
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The browser's address over the admin API: set, turned off, reset, tried, and kept across restarts. */
class BrowserSettingsApiTest {
    @TempDir
    lateinit var dir: Path

    private val a = FakeCdp()
    private val b = FakeCdp()
    private var service: TestService? = null

    @AfterEach
    fun stop() {
        service?.close()
        a.close()
        b.close()
    }

    private fun launch(environment: WebViewConfig? = null): TestService {
        service?.close()
        return TestService(dir.resolve("data"), webView = environment).also { service = it }
    }

    private fun get() = runBlocking { service!!.integrations.getBrowser(getBrowserRequest {}) }.browser

    private fun set(address: String) =
        runBlocking {
            service!!.integrations.setBrowser(setBrowserRequest { setting = browserSetting { url = address } })
        }.browser

    private fun reset() = runBlocking { service!!.integrations.setBrowser(setBrowserRequest {}) }.browser

    private fun tryAddress(address: String) = runBlocking { service!!.integrations.testBrowser(testBrowserRequest { url = address }) }

    private fun refused(call: () -> Unit) {
        val status = assertFailsWith<StatusException> { call() }.status
        assertEquals(Status.Code.INVALID_ARGUMENT, status.code, status.toString())
        assertFalse("hunter2" in status.description.orEmpty(), status.description)
    }

    @Test
    fun `the browser is turned on, changed, turned off and reset without a restart, and the setting survives one`() {
        launch()
        assertEquals(BrowserAddressSource.BROWSER_ADDRESS_SOURCE_NONE, get().addressSource)
        assertFalse(get().configured)

        var browser = set(a.url)
        assertTrue(browser.configured && browser.up, browser.toString())
        assertEquals(a.url, browser.url)
        assertEquals(BrowserAddressSource.BROWSER_ADDRESS_SOURCE_STORED, browser.addressSource)

        browser = set(b.url)
        assertEquals(b.url, browser.url)
        assertTrue(browser.up)
        launch()
        assertEquals(b.url, get().url)

        browser = set("")
        assertFalse(browser.configured)
        assertEquals("", browser.url)
        assertEquals(BrowserAddressSource.BROWSER_ADDRESS_SOURCE_STORED, browser.addressSource)
        // Off stays off, though the environment names a browser.
        launch(WebViewLimits().at(a.url))
        assertFalse(get().configured)

        browser = reset()
        assertEquals(a.url, browser.url)
        assertEquals(BrowserAddressSource.BROWSER_ADDRESS_SOURCE_ENVIRONMENT, browser.addressSource)
        assertFalse(dir.resolve("data/config/browser.json").exists())
    }

    @Test
    fun `the environment's address is shown without what may be a token`() {
        launch(WebViewLimits().at("${a.url}/hunter2/devtools?token=hunter2"))
        assertEquals("${a.url}/…", get().url)
        assertFalse("hunter2" in service!!.send("GET", "/v1/admin/browser", "").body())
    }

    @Test
    fun `credentials and invalid addresses are refused and change nothing`() {
        launch()
        set(a.url)
        refused { set("http://alice:hunter2@localhost:${b.port}") }
        refused { set("hunter2") }
        refused { set("http://localhost:${b.port}?token=hunter2") }
        refused { tryAddress("http://alice:hunter2@localhost:${b.port}") }
        refused { tryAddress("hunter2") }
        assertEquals(a.url, get().url)
        assertEquals(0, b.connections.get())
    }

    @Test
    fun `an address is tried without using it`() {
        launch()
        // The answer to the test's script.
        b.handler = { command ->
            if (command.method == "Runtime.evaluate") {
                FakeCdp.Result(
                    buildJsonObject {
                        put(
                            "result",
                            buildJsonObject {
                                put("type", JsonPrimitive("number"))
                                put("value", JsonPrimitive(42))
                            },
                        )
                    },
                )
            } else {
                null
            }
        }
        val result = tryAddress(b.url)
        assertTrue(result.ok, result.message)
        assertEquals("", result.product)
        assertFalse(result.hasLatency())
        assertFalse(get().configured)
        assertFalse(dir.resolve("data/config/browser.json").exists())
        assertTrue(b.sent("Target.createTarget").isNotEmpty())

        val unreachable = tryAddress("http://localhost:1")
        assertFalse(unreachable.ok)
        assertContains(unreachable.message, "can't reach the browser")
    }

    @Test
    fun `tries of an address that never answers in full don't hold up the browser in use`() {
        launch()
        set(a.url)
        TrickleServer().use { bad ->
            runBlocking {
                val tries =
                    List(4) {
                        async(Dispatchers.IO) {
                            service!!.integrations.testBrowser(testBrowserRequest { url = bad.url })
                        }
                    }
                withTimeout(10_000) { while (bad.requests.get() < tries.size) delay(10) }

                // The browser in use has to be found again, while every try is still waiting.
                a.dropConnections()
                withTimeout(10_000) {
                    while (a.connections.get() < 2) {
                        service!!.integrations.getBrowser(getBrowserRequest {})
                        delay(10)
                    }
                }
                assertTrue(tries.none { it.isCompleted }, "a try ended before the browser was back")

                withTimeout(20_000) { tries.awaitAll() }.forEach { assertFalse(it.ok, it.message) }
            }
        }
    }

    @Test
    fun `trying an address follows no redirect`() {
        launch()
        MockWebServer().use { redirect ->
            redirect.enqueue(
                MockResponse
                    .Builder()
                    .code(302)
                    .addHeader("Location", "${b.url}/json/version")
                    .build(),
            )
            redirect.start()
            val result = tryAddress("http://localhost:${redirect.port}")
            assertFalse(result.ok)
            assertContains(result.message, "302")
        }
        assertEquals(0, b.connections.get())
    }

    @Test
    fun `over HTTP the setting is a PUT`() {
        launch()
        val set = service!!.send("PUT", "/v1/admin/browser", """{"setting": {"url": "${a.url}"}}""")
        assertEquals(200, set.statusCode(), set.body())
        assertEquals(a.url, get().url)
        assertEquals(200, service!!.send("PUT", "/v1/admin/browser", """{"setting": {"url": ""}}""").statusCode())
        assertEquals(BrowserAddressSource.BROWSER_ADDRESS_SOURCE_STORED, get().addressSource)
        assertFalse(get().configured)
        assertEquals(200, service!!.send("PUT", "/v1/admin/browser", "{}").statusCode())
        assertEquals(BrowserAddressSource.BROWSER_ADDRESS_SOURCE_NONE, get().addressSource)
        set(a.url)
        // A field it doesn't take mustn't pass for none, which would undo the setting.
        listOf(
            """{"url": "${a.url}"}""",
            """{"setting": {"urll": "${a.url}"}}""",
            """{"settings": {"url": "${a.url}"}}""",
            """{"hunter2": 1}""",
            "hunter2",
        ).forEach { body ->
            val answer = service!!.send("PUT", "/v1/admin/browser", body)
            assertEquals(400, answer.statusCode(), "$body: ${answer.body()}")
            assertFalse("hunter2" in answer.body(), answer.body())
            assertEquals(a.url, get().url, body)
        }
        val refused = service!!.send("PUT", "/v1/admin/browser", """{"setting": {"url": "http://alice:hunter2@localhost"}}""")
        assertEquals(400, refused.statusCode())
        assertFalse("hunter2" in refused.body(), refused.body())
    }

    @Test
    fun `only an admin may read, set or try it`() {
        launch()
        val key =
            runBlocking {
                service!!
                    .stub<MihonClientsServiceCoroutineStub>()
                    .createClient(
                        createClientRequest {
                            name = "writer"
                            scopes += Scopes.SOURCES_WRITE
                        },
                    ).apiKey
            }
        for ((token, code) in listOf(null to Status.Code.UNAUTHENTICATED, key to Status.Code.PERMISSION_DENIED)) {
            val stub = service!!.stub<MihonIntegrationsServiceCoroutineStub>(token)
            val calls =
                listOf<suspend () -> Any>(
                    { stub.getBrowser(getBrowserRequest {}) },
                    { stub.setBrowser(setBrowserRequest { setting = browserSetting { url = a.url } }) },
                    { stub.testBrowser(testBrowserRequest { url = a.url }) },
                )
            calls.forEach { call ->
                assertEquals(code, assertFailsWith<StatusException> { runBlocking { call() } }.status.code)
            }
        }
        assertEquals(0, a.connections.get())
    }
}
