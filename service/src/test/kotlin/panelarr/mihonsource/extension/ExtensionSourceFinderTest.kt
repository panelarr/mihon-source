// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.extension

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.compat.AndroidHost
import panelarr.mihonsource.compat.SourceCaller
import panelarr.mihonsource.compat.SourceFinder
import panelarr.mihonsource.compat.WebCookieStores
import panelarr.mihonsource.fixtures.TestExtensions
import panelarr.mihonsource.network.FileCookieJar
import panelarr.mihonsource.network.JarCookieStore
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Telling the source of extension code that runs on a thread the host doesn't know. */
class ExtensionSourceFinderTest {
    @TempDir
    lateinit var dir: Path

    private data class Hosted(
        override val id: Long,
        override val lang: String,
    ) : HostedSource {
        override val name = "Source $id"
    }

    @AfterEach
    fun tearDown() {
        AndroidHost.sourceFinder = null
        AndroidHost.cookieStores = null
    }

    /** Installs the WebView fixture as providing [sources]; returns its code that reads `CookieManager`. */
    private fun install(vararg sources: Hosted): Callable<*> {
        var loader: ClassLoader? = null
        val extensions =
            ExtensionManager(
                dir.resolve("extensions"),
                { classLoader, _, _ ->
                    loader = classLoader
                    sources.toList()
                },
            )
        val incoming = extensions.newIncomingFile()
        Files.copy(TestExtensions.webview, incoming, StandardCopyOption.REPLACE_EXISTING)
        runBlocking { extensions.install(incoming, ExtensionRecord.Origin.Upload("webview.jar")) }
        AndroidHost.sourceFinder = ExtensionSourceFinder(extensions)
        AndroidHost.cookieStores =
            WebCookieStores { id ->
                JarCookieStore { FileCookieJar(dir.resolve("$id.json")) }.also { it.setCookie("http://site.example/", "source=$id") }
            }
        return loader!!
            .loadClass("panelarr.testext.webview.CookieProbe")
            .getDeclaredConstructor()
            .newInstance() as Callable<*>
    }

    private fun onOwnThread(code: Callable<*>): Any? {
        val task = FutureTask(code)
        thread { task.run() }
        return task.get()
    }

    @Test
    fun `an extension's only source is found from its code`() {
        assertEquals("source=7", onOwnThread(install(Hosted(7, "en"))))
        assertNull(AndroidHost.sourceFinder!!.find(), "code of no extension has no source")
    }

    /** What [ExtensionSourceFinder.candidates] answers when asked from inside [code]. */
    private fun candidatesSeenBy(code: Callable<*>): List<Long>? {
        val finder = AndroidHost.sourceFinder as ExtensionSourceFinder
        var seen: List<Long>? = null
        AndroidHost.sourceFinder = SourceFinder { finder.find().also { seen = finder.candidates() } }
        onOwnThread(code)
        AndroidHost.sourceFinder = finder
        return seen
    }

    @Test
    fun `every source of the calling code's extension is a candidate`() {
        val probe = install(Hosted(7, "en"), Hosted(8, "fr"))
        assertEquals(listOf(7L, 8L), candidatesSeenBy(probe))
        val finder = AndroidHost.sourceFinder as ExtensionSourceFinder
        assertEquals(emptyList(), finder.candidates(), "code of no extension has no candidates")
    }

    @Test
    fun `with several sources it doesn't guess, and CookieManager holds nothing they could share`() {
        val probe = install(Hosted(7, "en"), Hosted(8, "fr"))
        assertNull(onOwnThread(probe))
        // Where the host knows the thread, nothing changes.
        assertEquals("source=8", SourceCaller.with(8L) { probe.call() })
    }
}
