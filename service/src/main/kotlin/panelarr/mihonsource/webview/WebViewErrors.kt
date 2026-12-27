// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import android.webkit.WebView
import java.io.IOException

/** Something went wrong talking to the browser service. */
open class WebViewException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** The browser service is configured but can't be reached, or the connection dropped. */
open class WebViewUnavailableException(
    message: String,
    cause: Throwable? = null,
) : WebViewException(message, cause)

/** The browser was replaced or turned off while it was in use, so what ran in it ended. The next try uses the new one. */
class BrowserChangedException : WebViewUnavailableException("the browser service was changed or turned off meanwhile")

/** There's no browser: it was turned off after the view was made. */
class NoBrowserException : WebViewException(WebView.MESSAGE_UNSUPPORTED)

/** A command, or a page load, took longer than allowed. */
class CdpTimeoutException(
    message: String,
) : WebViewException(message)

/** The browser answered a command with an error, or with something unexpected. */
class CdpProtocolException(
    message: String,
    val code: Long? = null,
) : WebViewException(message)

/** A page didn't load: a network error, or a page that doesn't exist. */
class CdpLoadException(
    message: String,
) : WebViewException(message)

/** The source's settings ask for something the browser can't do, such as a SOCKS proxy with a password. */
class WebViewSettingsException(
    message: String,
) : WebViewException(message)
