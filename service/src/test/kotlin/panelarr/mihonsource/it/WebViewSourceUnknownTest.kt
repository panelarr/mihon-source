// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.it

import com.google.rpc.ErrorInfo
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.protobuf.StatusProto
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.fixtures.TestExtensions
import panelarr.mihonsource.mihon.SourceErrors
import panelarr.source.v1.SourceCapability
import panelarr.source.v1.listSourcesRequest
import panelarr.source.v1.searchRequest
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * With a browser configured, an extension with several sources that builds a WebView on a
 * thread of its own is refused: nobody can tell which source the view is for. The refusal
 * happens before the browser is used, so nothing has to listen at its address.
 */
class WebViewSourceUnknownTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `a view whose source can't be told is refused, counted and explained`() {
        val jar =
            TestExtensions.withManifest(TestExtensions.webview, dir.resolve("factory.jar")) {
                it.replace("\".WebViewTestSource\"", "\".WebViewTestFactory\"")
            }
        TestService(dir.resolve("data"), webView = WebViewConfig("http://127.0.0.1:1")).use { service ->
            service.install(jar)
            val sources = runBlocking { service.sources.listSources(listSourcesRequest {}) }.sourcesList
            assertEquals(2, sources.size)
            sources.forEach { assertFalse(SourceCapability.SOURCE_CAPABILITY_NEEDS_WEBVIEW in it.capabilitiesList) }

            val error =
                assertFailsWith<StatusException> {
                    runBlocking {
                        service.sources.search(
                            searchRequest {
                                sourceId = sources.first().id
                                page = 1
                                query = "own thread"
                            },
                        )
                    }
                }

            assertEquals(Status.Code.UNIMPLEMENTED, error.status.code)
            val info =
                StatusProto
                    .fromThrowable(error)!!
                    .detailsList
                    .single { it.`is`(ErrorInfo::class.java) }
                    .unpack(ErrorInfo::class.java)
            assertEquals("UNSUPPORTED", info.reason)
            assertEquals(SourceErrors.WEBVIEW_SOURCE_UNKNOWN, info.metadataMap[SourceErrors.DETAIL])
            val metrics = String(service.get("/metrics").body())
            assertContains(metrics, """mihon_webview_refusals_total{cause="source_unknown"} 1.0""")
        }
    }
}
