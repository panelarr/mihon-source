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
        val loader =
            stack.walk { frames ->
                frames
                    .map { it.declaringClass.classLoader }
                    .filter { it is ExtensionClassLoader }
                    .findFirst()
                    .orElse(null)
            }
        // All its sources, also in languages it doesn't offer: any of them may be the caller.
        val sources = extensions.list().firstOrNull { loader != null && it.classLoader === loader }?.sources
        sources?.singleOrNull()?.let { return it.id }
        val name = loader?.name ?: "unknown code"
        if (warned.add(name)) {
            log.warn(
                "Can't tell which source of {} uses a WebView or CookieManager on a thread of its own; its pages and cookies are refused",
                name,
            )
        }
        return null
    }
}
