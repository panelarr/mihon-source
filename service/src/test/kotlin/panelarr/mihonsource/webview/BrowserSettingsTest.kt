// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.config.WebViewLimits
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The stored browser setting: what it overrides, what survives a start, and what a bad one does. */
class BrowserSettingsTest {
    @TempDir
    lateinit var dir: Path

    private val environment = WebViewLimits().at("http://env.invalid:9222")
    private val file get() = dir.resolve("config/browser.json")
    private val opened = mutableListOf<BrowserSettings>()
    private val log = ListAppender<ILoggingEvent>().apply { start() }
    private val logger = LoggerFactory.getLogger("panelarr.mihonsource") as Logger

    init {
        logger.addAppender(log)
    }

    @AfterEach
    fun tearDown() {
        logger.detachAppender(log)
        opened.forEach { it.browsers.close() }
    }

    private fun settings(env: WebViewConfig? = environment) = BrowserSettings(file, env, WebViewLimits()).also { opened += it }

    private fun BrowserSettings.address() = browsers.current?.address

    private fun stored(url: String?) = BrowserSettings.Shown(BrowserSettings.Source.STORED, url)

    private val fromEnvironment = BrowserSettings.Shown(BrowserSettings.Source.ENVIRONMENT, "http://env.invalid:9222")

    @Test
    fun `with nothing stored the environment decides`() {
        assertEquals("env.invalid:9222", settings().address())
        assertEquals(fromEnvironment, settings().shown())
        val without = settings(env = null)
        assertNull(without.address())
        assertEquals(BrowserSettings.Shown(BrowserSettings.Source.NONE, null), without.shown())
        assertFalse(file.exists())
    }

    @Test
    fun `a stored address or off overrides the environment until it's reset, and a start isn't a change`() {
        settings().set("http://stored.invalid:9222/")

        val restarted = settings()
        assertEquals("stored.invalid:9222", restarted.address())
        assertEquals(stored("http://stored.invalid:9222"), restarted.shown())
        assertNull(restarted.browsers.changedAt)

        restarted.set("")
        assertNull(restarted.address())
        assertEquals(stored(null), restarted.shown())
        val off = settings()
        assertNull(off.address())
        assertEquals(stored(null), off.shown())
        assertNull(off.browsers.changedAt)

        off.set(null)
        assertEquals("env.invalid:9222", off.address())
        assertEquals(fromEnvironment, off.shown())
        assertFalse(file.exists())
        assertEquals(fromEnvironment, settings().shown())
    }

    @Test
    fun `the stored setting is private to its owner, also after a change`() {
        val settings = settings()
        val private = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        settings.set("http://stored.invalid:9222")
        assertEquals(private, Files.getPosixFilePermissions(file))
        settings.set("")
        assertEquals(private, Files.getPosixFilePermissions(file))
    }

    @Test
    fun `the address in use already is stored too`() {
        settings().set("http://env.invalid:9222")
        assertEquals(stored("http://env.invalid:9222"), settings(env = null).shown())
    }

    @Test
    fun `an address that's refused changes nothing`() {
        val settings = settings()
        assertFailsWith<IllegalArgumentException> { settings.set("http://alice:hunter2@stored.invalid") }
        assertFailsWith<IllegalArgumentException> { settings.set("stored.invalid:9222") }
        assertEquals("env.invalid:9222", settings.address())
        assertFalse(file.exists())
    }

    @Test
    fun `nothing is applied when the setting can't be stored`() {
        // A file where the settings' directory belongs.
        dir.resolve("config").writeText("")
        val settings = settings()
        assertFailsWith<IOException> { settings.set("http://stored.invalid:9222") }
        assertFailsWith<IOException> { settings.set("") }
        assertEquals("env.invalid:9222", settings.address())
        assertEquals(fromEnvironment, settings.shown())
        assertNull(settings.browsers.changedAt)
    }

    @Test
    fun `a stored value that can't be used leaves the environment's, with a warning that doesn't quote it`() {
        file.parent.createDirectories()
        listOf(
            """{"off": false, "url": "http://alice:hunter2@stored.invalid"}""",
            """{"off": false, "url": "hunter2"}""",
            """{"off": false, "url": ""}""",
            """{"url": "http://hunter2.invalid"}""",
            """{}""",
            "hunter2",
        ).forEach { content ->
            file.writeText(content)
            log.list.clear()
            val settings = settings()
            assertEquals("env.invalid:9222", settings.address(), content)
            assertEquals(fromEnvironment, settings.shown(), content)
            assertTrue(log.list.isNotEmpty(), "nothing was logged for $content")
            log.list.forEach { assertFalse("hunter2" in it.formattedMessage, it.formattedMessage) }
        }
    }

    @Test
    fun `a setting that can't be read at all doesn't stop the start`() {
        file.createDirectories()
        assertEquals("env.invalid:9222", settings().address())
    }
}
