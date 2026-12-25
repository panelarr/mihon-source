// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.extension

import org.slf4j.LoggerFactory
import panelarr.mihonsource.compat.SourceFinder
import java.util.concurrent.ConcurrentHashMap

/**
 * Tells which source calls on a thread the host didn't mark, such as one the extension
 * started or a dispatcher it switched to: the calling code's classloader names its extension.
 * That's enough when the extension has one source. With several, the code could work for any
 * of them, so the answer is null rather than a guess.
 */
class ExtensionSourceFinder(
    private val extensions: ExtensionManager,
) : SourceFinder {
    private val log = LoggerFactory.getLogger(ExtensionSourceFinder::class.java)
    private val stack = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)

    /** Extensions already warned about, so a busy one doesn't fill the log. */
    private val warned = ConcurrentHashMap.newKeySet<String>()

    override fun find(): Long? {
        val loader = callingExtension()
        val sources = sourcesOf(loader)
        sources?.singleOrNull()?.let { return it }
        val name = loader?.name ?: "unknown code"
        // An extension isn't listed until it has loaded.
        val cause =
            when {
                loader == null -> "outside any extension"
                sources == null -> "while it loads, before its sources are known"
                else -> "on a thread of its own, and it doesn't have exactly one source"
            }
        if (warned.add("$name: $cause")) {
            log.warn("Can't tell which source of {} uses a WebView or CookieManager {}; its pages and cookies are refused", name, cause)
        }
        return null
    }

    /** The sources of the calling code's extension, any of which may be the caller. Empty when unknown. */
    fun candidates(): List<Long> = sourcesOf(callingExtension()).orEmpty()

    private fun callingExtension(): ClassLoader? =
        stack.walk { frames ->
            frames
                .map { it.declaringClass.classLoader }
                .filter { it is ExtensionClassLoader }
                .findFirst()
                .orElse(null)
        }

    /** All of them, also in languages the extension doesn't offer; null when [loader]'s extension isn't listed. */
    private fun sourcesOf(loader: ClassLoader?): List<Long>? =
        loader?.let { wanted ->
            extensions
                .list()
                .firstOrNull { it.classLoader === wanted }
                ?.sources
                ?.map { it.id }
        }
}
