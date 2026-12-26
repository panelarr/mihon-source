// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What a jar takes from work that started before a clear or an import. */
class CookieClearsTest {
    @TempDir
    lateinit var dir: Path

    private val site = "https://www.site.example/".toHttpUrl()
    private val other = "https://other.example/".toHttpUrl()

    private val jar by lazy { FileCookieJar(dir.resolve("jar.json")) }

    private fun save(
        url: okhttp3.HttpUrl,
        cookie: String,
    ) = jar.saveFromResponse(url, listOf(Cookie.parse(url, cookie)!!))

    private fun values() = jar.all().associate { it.name to it.value }

    @Test
    fun `a response to a request from before a clear stores nothing`() {
        save(site, "session=old")
        CookieClears.during {
            jar.erase()
            save(site, "session=late")
            jar.merge(listOf(Cookie.parse(site, "merged=late")!!))
        }
        assertEquals(emptyMap(), values())
        // A request made after the clear does store its cookies, as does code outside any request.
        CookieClears.during { save(site, "session=new") }
        save(site, "other=1")
        assertEquals(mapOf("session" to "new", "other" to "1"), values())
    }

    @Test
    fun `clearing one domain leaves the others alone, also for requests running meanwhile`() {
        save(site, "a=1; Domain=site.example")
        save(site, "b=1")
        save(other, "c=1")
        CookieClears.during {
            assertEquals(2, jar.erase("site.example"))
            save(site, "a=late")
            save(other, "c=2")
        }
        assertEquals(mapOf("c" to "2"), values())
        assertEquals(mapOf("c" to "2"), FileCookieJar(dir.resolve("jar.json")).all().associate { it.name to it.value })
    }

    @Test
    fun `a late response doesn't replace an imported login`() {
        CookieClears.during {
            jar.replace(listOf(Cookie.parse(site, "session=imported")!!))
            save(site, "session=late")
        }
        assertEquals(mapOf("session" to "imported"), values())
    }

    @Test
    fun `a late response can't put a login for the parent domain beside an imported one`() {
        CookieClears.during {
            jar.replace(listOf(Cookie.parse(site, "session=imported")!!))
            save(site, "session=late; Domain=site.example")
            save(other, "session=elsewhere")
        }
        assertEquals(listOf("imported"), jar.get(site).map { it.value })
        assertEquals(listOf("elsewhere"), jar.get(other).map { it.value })
    }

    @Test
    fun `an import or clear that couldn't be written is written when repeated`() {
        val file = dir.resolve("jar.json")
        val login = listOf(Cookie.parse(site, "session=imported")!!)

        fun blockWrites() {
            Files.deleteIfExists(file)
            Files.createDirectories(file.resolve("blocker"))
        }

        fun allowWrites() {
            Files.delete(file.resolve("blocker"))
            Files.delete(file)
        }

        jar.all()
        blockWrites()
        assertFailsWith<IOException> { jar.replace(login) }
        allowWrites()
        jar.replace(login)
        assertEquals(listOf("imported"), FileCookieJar(file).all().map { it.value })

        blockWrites()
        assertFailsWith<IOException> { jar.erase() }
        allowWrites()
        jar.erase()
        assertEquals("[]", Files.readString(file).filterNot { it.isWhitespace() })
    }

    @Test
    fun `session cookies stay session cookies after a reload`() {
        val file = dir.resolve("jar.json")
        save(site, "session=1")
        save(site, "kept=2; Max-Age=3600")
        val first = Files.readString(file)

        fun persistence() = FileCookieJar(file).all().associate { it.name to it.persistent }
        assertEquals(mapOf("session" to false, "kept" to true), persistence())

        // As an earlier version rewrote it after a restart: persistent, until the latest date there is.
        Files.writeString(file, first.replace(Regex("\"persistent\": false"), "\"persistent\": true"))
        assertEquals(mapOf("session" to false, "kept" to true), persistence())
    }
}
