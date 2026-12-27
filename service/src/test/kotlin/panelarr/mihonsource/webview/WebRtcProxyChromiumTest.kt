// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.jupiter.api.io.TempDir
import panelarr.mihonsource.compat.AndroidHost
import panelarr.mihonsource.compat.SourceCaller
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.fixtures.HeadlessChromium
import panelarr.mihonsource.network.EffectiveProfile
import panelarr.mihonsource.network.FileCookieJar
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.nio.file.Path
import java.time.Duration
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * WebRTC can't send UDP past a source's proxy. A page in a source's context with a proxy asks a
 * STUN server for its address; the server is a UDP socket here, so every packet Chromium sends
 * to it is counted. With the browser's flag nothing arrives. Without it the packets do arrive,
 * which shows the probe would have seen a leak had the flag been missing.
 */
class WebRtcProxyChromiumTest {
    @Test
    fun `with the flag, a page's WebRTC sends no UDP past its source's proxy`(
        @TempDir dir: Path,
    ) {
        assertEquals(0, stunPackets(dir, listOf(PROXY_ONLY_UDP), stopOnPacket = false))
    }

    @Test
    fun `without the flag, a page's WebRTC reaches the STUN socket directly`(
        @TempDir dir: Path,
    ) {
        assertTrue(
            stunPackets(dir, emptyList(), stopOnPacket = true) >= 1,
            "the probe must see WebRTC's packets without the flag",
        )
    }

    /**
     * Runs the probe page in a source's proxied context, on a browser started with [flags], and returns
     * how many packets the STUN socket got. With [stopOnPacket], it stops waiting for the page as soon
     * as the first packet has arrived.
     */
    private fun stunPackets(
        dir: Path,
        flags: List<String>,
        stopOnPacket: Boolean,
    ): Int {
        val received = AtomicInteger()
        DatagramSocket(0).use { stun ->
            thread(isDaemon = true, name = "stun-probe") {
                val buffer = ByteArray(1500)
                while (true) {
                    try {
                        stun.receive(DatagramPacket(buffer, buffer.size))
                        received.incrementAndGet()
                    } catch (_: SocketException) {
                        return@thread
                    }
                }
            }
            val stunAddress = "${hostAddress()}:${stun.localPort}"
            PageProxy(probePage(stunAddress)).use { proxy ->
                HeadlessChromium.start(flags = flags).use { chromium ->
                    val config = WebViewConfig(chromium.url, loadTimeout = Duration.ofSeconds(LOAD_SECONDS))
                    val browser = CdpBrowser(config)
                    try {
                        settings[SOURCE] =
                            WebViewSourceSettings(
                                EffectiveProfile.Proxy(java.net.Proxy.Type.HTTP, "127.0.0.1", proxy.port, null, null),
                                { host -> "PanelarrTest/$SOURCE (+$host)" },
                                FileCookieJar(dir.resolve("cookies.json")),
                            )
                        AndroidHost.webViewProvider = CdpWebViewProvider({ browser }, config.loadTimeout, ::sourceSettings)
                        val view = load("http://probe.test/page")
                        awaitProbe(view, received, stopOnPacket)
                        // Let a packet that is still on its way land before counting.
                        if (!stopOnPacket) Thread.sleep(LATE_PACKET_MILLIS)
                    } finally {
                        views.forEach { view -> Handler(Looper.getMainLooper()).post { view.destroy() } }
                        views.clear()
                        AndroidHost.webViewProvider = null
                        browser.close()
                    }
                }
            }
        }
        return received.get()
    }

    private fun sourceSettings(id: Long): WebViewSourceSettings = settings[id] ?: fail("no settings for source $id")

    /** Loads [url] in a new view of the source and waits until its page has finished. */
    private fun load(url: String): WebView {
        val finished = LinkedBlockingQueue<String>()
        val view = SourceCaller.with(SOURCE) { WebView(AndroidHost.application) }
        views += view
        view.settings.javaScriptEnabled = true
        view.webViewClient =
            object : WebViewClient() {
                override fun onPageFinished(
                    view: WebView,
                    url: String,
                ) {
                    finished += url
                }
            }
        view.loadUrl(url)
        val done =
            finished.poll(LOAD_SECONDS, TimeUnit.SECONDS) ?: fail("the page didn't finish within ${LOAD_SECONDS}s")
        assertEquals(url, done)
        return view
    }

    /**
     * Waits until the probe page has gathered its candidates. A page that failed, or gave up with
     * "timeout", fails the test. With [stopOnPacket], returns as soon as the STUN socket has a packet.
     */
    private fun awaitProbe(
        view: WebView,
        received: AtomicInteger,
        stopOnPacket: Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOAD_SECONDS)
        while (true) {
            if (stopOnPacket && received.get() > 0) return
            val title = evaluate(view, "document.title")
            if (title == "\"gathered\"") return
            if (title != "\"probing\"") fail("the probe page didn't gather candidates: $title")
            if (System.nanoTime() > deadline) fail("the probe page never finished")
            Thread.sleep(250)
        }
    }

    private fun evaluate(
        view: WebView,
        script: String,
    ): String {
        val answer = LinkedBlockingQueue<String>()
        view.evaluateJavascript(script) { answer += it }
        return answer.poll(LOAD_SECONDS, TimeUnit.SECONDS) ?: fail("no script result")
    }

    /** The probe page: it asks the STUN server for candidates and sets its title when gathering has finished. */
    private fun probePage(stunAddress: String): String =
        """
        <html><head><title>probing</title></head><body><script>
        var pc = new RTCPeerConnection({iceServers: [{urls: 'stun:$stunAddress'}]});
        pc.createDataChannel('probe');
        pc.onicegatheringstatechange = function () {
            if (pc.iceGatheringState === 'complete') document.title = 'gathered';
        };
        pc.createOffer().then(function (offer) { return pc.setLocalDescription(offer); })
            .catch(function (e) { document.title = 'failed: ' + e; });
        setTimeout(function () {
            if (document.title === 'probing') document.title = 'timeout';
        }, ${(LOAD_SECONDS - 5) * 1000});
        </script></body></html>
        """.trimIndent()

    /** A non-loopback IPv4 address of this host, so the page's STUN packets leave through a real interface. */
    private fun hostAddress(): String =
        Collections
            .list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses) }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress ?: error("no non-loopback IPv4 address to put the STUN socket on")

    /** A forward proxy that answers every request with [page], and nothing else. */
    private class PageProxy(
        page: String,
    ) : AutoCloseable {
        private val server = MockWebServer()
        val port: Int get() = server.port

        init {
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse
                            .Builder()
                            .addHeader("Content-Type", "text/html; charset=utf-8")
                            .body(page)
                            .build()
                }
            server.start()
        }

        override fun close() = server.close()
    }

    private companion object {
        const val SOURCE = 50L
        const val LOAD_SECONDS = 30L
        const val LATE_PACKET_MILLIS = 1000L
        const val PROXY_ONLY_UDP = "--force-webrtc-ip-handling-policy=disable_non_proxied_udp"
        val settings = ConcurrentHashMap<Long, WebViewSourceSettings>()
        val views = CopyOnWriteArrayList<WebView>()
    }
}
