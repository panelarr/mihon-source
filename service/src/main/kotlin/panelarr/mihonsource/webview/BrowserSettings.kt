// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.webview

import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import panelarr.mihonsource.config.WebViewConfig
import panelarr.mihonsource.config.WebViewLimits
import panelarr.mihonsource.metrics.Metrics
import panelarr.mihonsource.storage.JsonFile
import java.io.IOException
import java.nio.file.Path

/**
 * The browser setting in effect: the one stored over the API (kept in
 * `config/browser.json`), or else [environment], from `MIHON_WEBVIEW_*`. It makes [browsers]
 * with the browser that setting says, and is what changes it afterwards.
 */
class BrowserSettings(
    file: Path,
    private val environment: WebViewConfig?,
    /** For every browser, wherever its address comes from. */
    val limits: WebViewLimits,
    metrics: Metrics? = null,
) {
    /** A stored setting: [off], or the address [url]. No file means that nothing is stored. */
    @Serializable
    private data class Stored(
        val off: Boolean,
        val url: String,
    )

    /** Where the address in use comes from. */
    enum class Source { NONE, ENVIRONMENT, STORED }

    /** The setting as the API shows it; [url] is null when there's no browser. */
    data class Shown(
        val source: Source,
        val url: String?,
    )

    private val log = LoggerFactory.getLogger(BrowserSettings::class.java)
    private val store = JsonFile(file, Stored.serializer(), private = true)

    // Changes only under the lock on `this`, together with [browsers].
    private var stored: Stored? = load()

    val browsers = BrowserHolder(environment, limits, metrics, start = startingBrowser())

    @Synchronized
    fun shown(): Shown {
        val saved = stored
        return when {
            saved != null -> Shown(Source.STORED, saved.url.takeUnless { saved.off }?.let(BrowserAddress::shown))
            environment != null -> Shown(Source.ENVIRONMENT, BrowserAddress.shortened(environment.url))
            else -> Shown(Source.NONE, null)
        }
    }

    /**
     * Stores [url] and uses it at once; an empty one stores that there's no browser. Null
     * forgets what's stored, so the environment's applies again. An address that isn't
     * [accepted][BrowserAddress.require], or that can't be stored, changes nothing.
     */
    @Synchronized
    fun set(url: String?) {
        if (url == null) {
            store.delete()
            stored = null
            browsers.reset()
            return
        }
        val address = url.trim().takeIf { it.isNotEmpty() }?.let(BrowserAddress::require)
        val wanted = Stored(off = address == null, url = address.orEmpty())
        store.write(wanted)
        stored = wanted
        browsers.apply(address)
    }

    private fun startingBrowser(): WebViewConfig? {
        val saved = stored ?: return environment
        return if (saved.off) null else limits.at(saved.url)
    }

    /** What's stored, if it can be used. Never stops the start. */
    private fun load(): Stored? {
        val saved =
            try {
                store.read()
            } catch (e: IOException) {
                log.warn("Can't read the stored browser setting ({}); using the environment's", e.javaClass.simpleName)
                null
            } ?: return null
        if (saved.off) return saved
        return try {
            saved.copy(url = BrowserAddress.require(saved.url))
        } catch (e: IllegalArgumentException) {
            log.warn("Ignoring the stored browser setting, using the environment's: {}", e.message)
            null
        }
    }
}
