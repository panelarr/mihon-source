// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
