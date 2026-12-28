// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/** Far more than Chromium's `/json/version` takes, which is a few hundred bytes. */
private const val MAX_VERSION_BYTES = 64L * 1024

internal val REDIRECTS = 300..399

/** The browser's address answered with a redirect. Where to isn't said: it may hold a secret. */
internal fun redirected(code: Int) =
    WebViewUnavailableException(
        "the browser's address answered with a redirect (HTTP $code), which isn't followed: set the address of the browser itself",
    )

/**
 * The body of `/json/version`. Whatever answers there may never finish, or not stop: the
 * whole call is limited to [timeout], and the body in size. It runs on the client's own
 * threads, so a slow answer holds up neither a shared dispatcher nor another browser, and
 * cancelling ends it.
 */
internal suspend fun OkHttpClient.fetchVersion(
    request: Request,
    timeout: Duration,
): String =
    suspendCancellableCoroutine { continuation ->
        val call = newCall(request)
        call.timeout().timeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(
                    call: Call,
                    e: IOException,
                ) = continuation.resumeWithException(e)

                override fun onResponse(
                    call: Call,
                    response: Response,
                ) {
                    continuation.resumeWith(runCatching { response.use(::versionBody) })
                }
            },
        )
    }

private fun versionBody(response: Response): String {
    if (response.code in REDIRECTS) throw redirected(response.code)
    if (!response.isSuccessful) {
        throw WebViewUnavailableException("the browser answered HTTP ${response.code} on /json/version")
    }
    val source = response.body.source()
    if (source.request(MAX_VERSION_BYTES + 1)) {
        throw WebViewUnavailableException("the browser's answer on /json/version is too large")
    }
    return source.readUtf8()
}
