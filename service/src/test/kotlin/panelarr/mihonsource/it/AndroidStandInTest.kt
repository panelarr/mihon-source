// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.it

import com.google.rpc.ErrorInfo
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.protobuf.StatusProto
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.fixtures.FakeSite
import panelarr.mihonsource.fixtures.TestExtensions
import panelarr.mihonsource.fixtures.TestSigningKey
import panelarr.source.v1.listSourcesRequest
import panelarr.source.v1.searchRequest
import java.nio.file.Path
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What extensions find, and don't find, of the Android the service stands in for. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AndroidStandInTest {
    private lateinit var site: FakeSite
    private lateinit var service: TestService
    private lateinit var en: String
    private lateinit var lib14: String

    @BeforeAll
    fun start(
        @TempDir dir: Path,
    ) {
        site = FakeSite()
        System.setProperty("panelarr.testext.baseUrl", site.baseUrl)
        service = TestService(dir.resolve("data"))
        service.install(TestExtensions.lib16)
        service.install(TestExtensions.lib14Apk(TestSigningKey(), dir.resolve("lib14.apk")))
        val sources = runBlocking { service.sources.listSources(listSourcesRequest {}) }.sourcesList
        en = sources.single { it.name == "Lib16 Test" && it.lang == "en" }.id
        lib14 = sources.single { it.name == "Lib14 Test" }.id
    }

    @AfterAll
    fun stop() {
        service.close()
        site.close()
        System.clearProperty("panelarr.testext.baseUrl")
    }

    private val api get() = service.sources

    private fun searchFailure(
        source: String,
        search: String,
    ): StatusException =
        assertFailsWith {
            runBlocking {
                api.search(
                    searchRequest {
                        sourceId = source
                        query = search
                        page = 1
                    },
                )
            }
        }

    @Test
    fun `a refusal handled with Android's configuration ends in the extension's own words`() {
        val refused = searchFailure(en, "android:configuration")
        val language = Locale.getDefault().language
        assertEquals("the source failed: Exception: the site refused: $language 411", refused.status.description)
    }

    @Test
    fun `a class of an extension that holds a dialog can be used`() {
        assertEquals("the source failed: Exception: the site refused: no dialog", searchFailure(en, "android:dialog").status.description)
    }

    @Test
    fun `a failed static initialiser stays UNSUPPORTED on later calls`() {
        val expected =
            "this extension needs something the service doesn't have: " +
                "android.os.SystemClock.missingMethod(); the site's last answer was HTTP 403"
        // In this order: "holder" first meets the class after it has already failed.
        for (query in listOf("object", "object", "object", "holder", "holder", "holder")) {
            val failure = searchFailure(en, "android:$query")
            assertEquals("UNSUPPORTED", reason(failure), query)
            assertEquals(expected, failure.status.description, query)
        }
    }

    @Test
    fun `what the service lacks is UNSUPPORTED, named with the site's error answer`() {
        val lacks = "this extension needs something the service doesn't have: "
        val refused = "; the site's last answer was HTTP 403"
        val expected =
            mapOf(
                "android:class" to "android.absent.Gadget",
                "android:method" to "android.os.SystemClock.missingMethod()",
                "android:field" to "android.os.SystemClock.missingField",
                // Thrown in an interceptor, which OkHttp reports as an IOException around the Error.
                "android:interceptor" to "android.os.SystemClock.missingMethod()",
            )
        for ((query, what) in expected) {
            val failure = searchFailure(en, query)
            assertEquals(Status.Code.UNIMPLEMENTED, failure.status.code, query)
            assertEquals("UNSUPPORTED", reason(failure), query)
            assertEquals(lacks + what + refused, failure.status.description, query)
        }
    }

    @Test
    fun `what the service lacks is UNSUPPORTED from inside an Rx operator too`() {
        val failure = searchFailure(lib14, "android:missing")
        assertEquals("UNSUPPORTED", reason(failure))
        assertEquals(
            "this extension needs something the service doesn't have: android.os.SystemClock.missingMethod()",
            failure.status.description,
        )
    }

    private fun reason(e: StatusException): String? =
        StatusProto
            .fromThrowable(e)
            ?.detailsList
            ?.firstOrNull { it.`is`(ErrorInfo::class.java) }
            ?.unpack(ErrorInfo::class.java)
            ?.reason
}
