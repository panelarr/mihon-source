// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

/**
 * Tells a source's code reaching for a class or member this service doesn't have (an Android
 * method the stand-ins lack, say) from its other failures.
 */
internal object MissingInService {
    private const val MAX_NAME = 300
    private const val REMEMBERED = 500

    // The service's own code: something missing from it is its fault, whoever ran into it.
    private const val OWN_PACKAGE = "panelarr.mihonsource."

    // What the JVM says of an initialiser that failed earlier: the class is there.
    private const val FAILED_INITIALISER = "Could not initialize class "
    private val MISSING_FIELD = Regex("""Class (\S+) does not have member field '\S+ (\S+)'""")

    // All that's left of the Error an initialiser failed with: its type and message, as text.
    private val KEPT_ERROR = Regex("""Exception java\.lang\.(\w+)(?:: (.*))? \[in thread ".*"]""", RegexOption.DOT_MATCHES_ALL)

    // Classes whose initialiser failed on something missing. A class that only refers to such a
    // class after it failed is told nothing but that class's name, on every call after its first.
    private val failedClasses = RecentMap<Pair<String, String>, String>(REMEMBERED)

    /**
     * What [error] or its causes say is missing, such as `android.x.Y.z()`, or null when it isn't
     * about that. Suppressed errors don't count: they are attempts that the failure isn't about.
     * [extension] is whose code failed.
     */
    fun find(
        error: Throwable,
        extension: String = "",
    ): String? {
        val causes = generateSequence(error) { it.cause }.take(MAX_CAUSES).toList()
        val what =
            causes.firstNotNullOfOrNull(::named)
                ?: causes.firstNotNullOfOrNull { cause -> failedClass(cause)?.let { failedClasses[extension to it] } }
                ?: return null
        // Every class that was being initialised has failed with it.
        for (frame in causes.flatMap { it.stackTrace.asList() }) {
            if (frame.methodName == "<clinit>") failedClasses[extension to frame.className] = what
        }
        return what
    }

    private fun failedClass(error: Throwable): String? =
        error.message
            ?.takeIf { error is NoClassDefFoundError && it.startsWith(FAILED_INITIALISER) }
            ?.removePrefix(FAILED_INITIALISER)

    private fun named(error: Throwable): String? =
        when (error) {
            is NoSuchMethodError, is NoSuchFieldError, is NoClassDefFoundError, is AbstractMethodError -> {
                named(error.javaClass.simpleName, error.message.orEmpty())
            }

            // Without a cause it was made by the JVM, to say what an initialiser failed with before.
            is ExceptionInInitializerError -> {
                error.message
                    ?.takeIf { error.cause == null }
                    ?.let(KEPT_ERROR::matchEntire)
                    ?.destructured
                    ?.let { (type, message) -> named(type, message) }
            }

            else -> {
                null
            }
        }

    private fun named(
        type: String,
        message: String,
    ): String? {
        val name =
            when (type) {
                // "'void a.B.c(int)'": the return type says nothing about what's missing.
                "NoSuchMethodError" -> {
                    message.removeSurrounding("'").substringAfter(' ')
                }

                "NoSuchFieldError" -> {
                    MISSING_FIELD.find(message)?.destructured?.let { (owner, field) -> "$owner.$field" } ?: message
                }

                "NoClassDefFoundError" -> {
                    if (message.startsWith(FAILED_INITIALISER)) return null
                    message.replace('/', '.')
                }

                "AbstractMethodError" -> {
                    message
                }

                else -> {
                    return null
                }
            }
        if (name.startsWith(OWN_PACKAGE)) return null
        // One line: an extension can throw these with any text of its own.
        return name
            .lineSequence()
            .first()
            .take(MAX_NAME)
            .ifBlank { type }
    }

    private const val MAX_CAUSES = 32
}
