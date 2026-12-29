// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

/**
 * Tells a source's code reaching for a class or member this service doesn't have (an Android
 * method the stand-ins lack, say) from its other failures.
 */
internal object MissingInService {
    private const val MAX_NAME = 300

    // What the JVM says of an initialiser that failed earlier: the class is there.
    private const val FAILED_INITIALISER = "Could not initialize class "
    private val MISSING_FIELD = Regex("""Class (\S+) does not have member field '\S+ (\S+)'""")

    /** What [error] says is missing, such as `android.x.Y.z()`, or null when it isn't about that. */
    fun find(error: Throwable): String? = chain(error).firstNotNullOfOrNull(::named)

    /**
     * [error], its causes and what they suppressed: OkHttp reports an Error thrown by an
     * interceptor of an asynchronous call as an IOException that only suppresses it.
     */
    private fun chain(error: Throwable): Sequence<Throwable> =
        sequence {
            val seen = HashSet<Throwable>()
            val queue = ArrayDeque(listOf(error))
            while (queue.isNotEmpty()) {
                val next = queue.removeFirst()
                if (!seen.add(next)) continue
                yield(next)
                next.cause?.let(queue::add)
                queue.addAll(next.suppressed)
            }
        }

    private fun named(error: Throwable): String? {
        val message = error.message.orEmpty()
        val name =
            when (error) {
                // "'void a.B.c(int)'": the return type says nothing about what's missing.
                is NoSuchMethodError -> {
                    message.removeSurrounding("'").substringAfter(' ')
                }

                is NoSuchFieldError -> {
                    MISSING_FIELD.find(message)?.destructured?.let { (type, field) -> "$type.$field" } ?: message
                }

                is NoClassDefFoundError -> {
                    message.takeUnless { it.startsWith(FAILED_INITIALISER) }?.replace('/', '.')
                }

                is AbstractMethodError -> {
                    message
                }

                else -> {
                    null
                }
            }
        // One line: an extension can throw these with any text of its own.
        return name
            ?.lineSequence()
            ?.firstOrNull()
            ?.take(MAX_NAME)
            ?.ifBlank { error.javaClass.simpleName }
    }
}
