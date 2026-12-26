// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import okhttp3.HttpUrl.Companion.toHttpUrl
import panelarr.mihonsource.network.CookieImport.SkipReason
import panelarr.mihonsource.network.CookieImport.Skipped
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The three import formats. Every value contains "s3cret", which must appear in nothing but the cookies. */
class CookieImportTest {
    private val parser = CookieImport(setOf("www.site.example"), now = { NOW_SECONDS * 1000 })

    private fun row(vararg fields: Any) = fields.joinToString("\t")

    private fun assertNoSecret(result: CookieImport.Result) = assertFalse("s3cret" in result.skipped.toString())

    @Test
    fun `cookies txt keeps scope and flags, and names what it skips`() {
        val text =
            listOf(
                "# Netscape HTTP Cookie File",
                row(".site.example", "TRUE", "/", "TRUE", FUTURE, "domain", "s3cret-1"),
                row("www.site.example", "FALSE", "/a", "FALSE", 0, "host", "s3cret-2"),
                "#HttpOnly_" + row(".site.example", "TRUE", "/", "FALSE", FUTURE, "hidden", "s3cret-3"),
                "",
                row(".site.example", "TRUE", "/", "FALSE", 1, "old", "s3cret-4"),
                row(".other.example", "TRUE", "/", "FALSE", FUTURE, "foreign", "s3cret-5"),
                "www.site.example s3cret-6",
                row(".site.example", "TRUE", "/", "FALSE", "s3cret-7", "shifted", "x"),
                row(".site.example", "TRUE", "/", "FALSE", FUTURE, "control", "s3cret${1.toChar()}"),
            ).joinToString("\r\n")
        val result = parser.netscape(text)

        val cookies = result.cookies.associateBy { it.name }
        assertEquals(setOf("domain", "host", "hidden"), cookies.keys)
        val domain = cookies.getValue("domain")
        assertTrue(domain.secure && !domain.hostOnly && !domain.httpOnly && domain.persistent)
        assertEquals(FUTURE * 1000, domain.expiresAt)
        val host = cookies.getValue("host")
        assertTrue(host.hostOnly && !host.secure && !host.persistent)
        assertEquals("/a", host.path)
        assertTrue(cookies.getValue("hidden").httpOnly)
        assertNull(domain.sameSite, "cookies.txt has no SameSite")
        assertEquals(
            listOf(
                Skipped(SkipReason.EXPIRED, 6, "old"),
                Skipped(SkipReason.OTHER_SITE, 7, "foreign"),
                Skipped(SkipReason.INVALID, 8),
                Skipped(SkipReason.INVALID, 9),
                Skipped(SkipReason.INVALID, 10),
            ),
            result.skipped,
        )
        assertNoSecret(result)
    }

    @Test
    fun `a JSON export keeps scope, flags and SameSite`() {
        val result =
            parser.json(
                """
                {"cookies": [
                  {"name": "domain", "value": "s3cret-1", "domain": ".site.example", "path": "/", "secure": true,
                   "sameSite": "no_restriction", "expirationDate": $FUTURE.5},
                  {"name": "host", "value": "s3cret-2", "domain": "www.site.example", "httpOnly": true,
                   "sameSite": "Lax", "expires": -1},
                  {"name": "flagged", "value": "s3cret-3", "domain": "api.site.example", "hostOnly": true,
                   "sameSite": "strict", "session": true, "expirationDate": 1},
                  {"name": "old", "value": "s3cret-4", "domain": ".site.example", "expirationDate": 1},
                  {"name": "foreign", "value": "s3cret-5", "domain": ".example"},
                  {"name": "nodomain", "value": "s3cret-6"},
                  {"name": "s3cret-7", "value": 7, "domain": ".site.example"},
                  "s3cret-8",
                  {"name": "bad", "value": "s3cret;9", "domain": ".site.example"}
                ]}
                """,
            )

        val cookies = result.cookies.associateBy { it.name }
        assertEquals(setOf("domain", "host", "flagged"), cookies.keys)
        val domain = cookies.getValue("domain")
        assertTrue(domain.secure && !domain.hostOnly && domain.persistent)
        assertEquals("None", domain.sameSite)
        val host = cookies.getValue("host")
        assertTrue(host.hostOnly && host.httpOnly && !host.persistent)
        assertEquals("Lax", host.sameSite)
        assertEquals("Strict", cookies.getValue("flagged").sameSite)
        assertFalse(cookies.getValue("flagged").persistent)
        assertEquals(
            listOf(
                Skipped(SkipReason.EXPIRED, 4, "old"),
                Skipped(SkipReason.OTHER_SITE, 5, "foreign"),
            ) + (6..9).map { Skipped(SkipReason.INVALID, it) },
            result.skipped,
        )
        assertNoSecret(result)
    }

    @Test
    fun `a JSON expiry is read in seconds or milliseconds, and one that can't be read isn't dropped`() {
        fun entry(
            name: String,
            expiry: String,
        ) = """{"name": "$name", "value": "s3cret", "domain": "site.example", $expiry}"""
        val entries =
            listOf(
                entry("millis", """"expirationDate": ${FUTURE * 1000}"""),
                entry("null", """"expirationDate": null"""),
                entry("minus", """"expires": -1"""),
                entry("fallback", """"expirationDate": null, "expires": $FUTURE"""),
                entry("oldMillis", """"expirationDate": ${PAST * 1000}"""),
                entry("iso", """"expirationDate": "2001-01-01T00:00:00Z""""),
                entry("http", """"expires": "Mon, 01 Jan 2001 00:00:00 GMT""""),
                entry("object", """"expires": {}"""),
                entry("nan", """"expires": "NaN""""),
                entry("negative", """"expires": -2"""),
            )
        val result = parser.json(entries.joinToString(prefix = "[", postfix = "]"))

        val cookies = result.cookies.associateBy { it.name }
        assertEquals(setOf("millis", "null", "minus", "fallback"), cookies.keys)
        assertEquals(FUTURE * 1000, cookies.getValue("millis").expiresAt)
        assertEquals(FUTURE * 1000, cookies.getValue("fallback").expiresAt)
        assertFalse(cookies.getValue("null").persistent || cookies.getValue("minus").persistent)
        assertEquals(
            listOf(Skipped(SkipReason.EXPIRED, 5, "oldMillis")) + (6..10).map { Skipped(SkipReason.INVALID, it) },
            result.skipped,
        )
        assertNoSecret(result)
    }

    @Test
    fun `an expiry in seconds up to the last second of year 9999 is kept, and milliseconds are still told apart`() {
        val json =
            parser.json(
                """
                [{"name": "far", "value": "s3cret-1", "domain": ".site.example", "expirationDate": $LAST_SECOND},
                 {"name": "nowMillis", "value": "s3cret-2", "domain": ".site.example", "expirationDate": ${FUTURE * 1000}},
                 {"name": "pastMillis", "value": "s3cret-3", "domain": ".site.example", "expirationDate": ${PAST * 1000}}]
                """,
            )
        val cookies = json.cookies.associateBy { it.name }
        assertEquals(setOf("far", "nowMillis"), cookies.keys)
        assertEquals(LAST_SECOND * 1000, cookies.getValue("far").expiresAt)
        assertEquals(FUTURE * 1000, cookies.getValue("nowMillis").expiresAt)
        assertEquals(listOf(Skipped(SkipReason.EXPIRED, 3, "pastMillis")), json.skipped)
        assertNoSecret(json)

        val netscape =
            parser.netscape(
                listOf(
                    row(".site.example", "TRUE", "/", "FALSE", LAST_SECOND, "far", "s3cret-4"),
                    row(".site.example", "TRUE", "/", "FALSE", FUTURE * 1000, "nowMillis", "s3cret-5"),
                    row(".site.example", "TRUE", "/", "FALSE", PAST * 1000, "pastMillis", "s3cret-6"),
                ).joinToString("\n"),
            )
        val fromText = netscape.cookies.associateBy { it.name }
        assertEquals(setOf("far", "nowMillis"), fromText.keys)
        assertEquals(LAST_SECOND * 1000, fromText.getValue("far").expiresAt)
        assertEquals(FUTURE * 1000, fromText.getValue("nowMillis").expiresAt)
        assertEquals(listOf(Skipped(SkipReason.EXPIRED, 3, "pastMillis")), netscape.skipped)
        assertNoSecret(netscape)
    }

    @Test
    fun `of cookies with the same name, domain and path the last one wins`() {
        val result = parser.header("a=1; a=2; b=3", "https://www.site.example/".toHttpUrl())
        assertEquals(listOf("a" to "2", "b" to "3"), result.cookies.map { it.name to it.value })
        assertEquals(emptyList(), result.skipped)
    }

    @Test
    fun `a Cookie header gives host-only session cookies of its URL`() {
        val result = parser.header("Cookie: a=s3cret-1; b=s3cret=2 ;s3cret-3; =s3cret-4;", "https://www.site.example/x".toHttpUrl())
        assertEquals(listOf("a" to "s3cret-1", "b" to "s3cret=2"), result.cookies.map { it.name to it.value })
        result.cookies.forEach {
            assertEquals("www.site.example", it.domain)
            // A header says nothing about expiry, HttpOnly or SameSite.
            assertTrue(it.hostOnly && it.secure && !it.persistent && !it.httpOnly && it.sameSite == null)
        }
        assertEquals(listOf(Skipped(SkipReason.INVALID, 3), Skipped(SkipReason.INVALID, 4)), result.skipped)
        assertNoSecret(result)
        assertFalse(
            parser
                .header("a=1", "http://www.site.example/".toHttpUrl())
                .cookies
                .single()
                .secure,
        )

        val refused = assertFailsWith<IllegalArgumentException> { parser.header("a=s3cret", "https://other.example/".toHttpUrl()) }
        assertFalse("s3cret" in refused.message.orEmpty())
    }

    @Test
    fun `addresses and single-label hosts match exactly`() {
        val local = CookieImport(setOf("127.0.0.1", "localhost"))
        val json =
            """[{"name": "a", "value": "1", "domain": "localhost"}, {"name": "b", "value": "1", "domain": "127.0.0.1"},
               {"name": "c", "value": "1", "domain": "127.0.0.2"}, {"name": "d", "value": "1", "domain": "other"}]"""
        assertEquals(listOf("a", "b"), local.json(json).cookies.map { it.name })
    }

    @Test
    fun `text that isn't JSON fails without quoting it, and too many cookies are refused`() {
        listOf("{\"s3cret\": ", "s3cret", "{\"name\": \"s3cret\"}").forEach { text ->
            val failure = assertFailsWith<IllegalArgumentException> { parser.json(text) }
            assertFalse("s3cret" in failure.stackTraceToString())
        }
        val many = (0..CookieImport.MAX_COOKIES).joinToString("; ") { "c$it=s3cret" }
        val failure = assertFailsWith<IllegalArgumentException> { parser.header(many, "https://site.example/".toHttpUrl()) }
        assertFalse("s3cret" in failure.message.orEmpty())
    }

    private companion object {
        const val NOW_SECONDS = 1_000_000_000L
        const val FUTURE = 2_000_000_000L
        const val PAST = 900_000_000L
        const val LAST_SECOND = 253_402_300_799L
    }
}
