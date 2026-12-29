// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.grpc.Status
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MissingInServiceTest {
    @Test
    fun `names what the JVM says is missing`() {
        val cases =
            mapOf(
                NoSuchMethodError("'android.x.Y android.x.Z.get(int, java.lang.String)'") to
                    "android.x.Z.get(int, java.lang.String)",
                NoSuchFieldError("Class android.x.Z does not have member field 'int count'") to "android.x.Z.count",
                NoClassDefFoundError("android/x/Z\$Inner") to "android.x.Z\$Inner",
                AbstractMethodError("Receiver class a.B does not define 'void c()'") to "Receiver class a.B does not define 'void c()'",
                NoSuchMethodError() to "NoSuchMethodError",
                NoSuchMethodError("one\ntwo") to "one",
            )
        for ((error, name) in cases) assertEquals(name, MissingInService.find(error))
    }

    @Test
    fun `looks through causes`() {
        val missing = NoClassDefFoundError("android/x/Z")
        assertEquals("android.x.Z", MissingInService.find(RuntimeException(missing)))
        // What OkHttp makes of an Error thrown by an interceptor of an asynchronous call.
        val canceled = IOException("canceled due to $missing", missing).apply { addSuppressed(missing) }
        assertEquals("android.x.Z", MissingInService.find(canceled))
    }

    @Test
    fun `an error that is only suppressed doesn't change what a failure is`() {
        val missing = NoClassDefFoundError("android/x/Z")
        val dropped = IOException("connection reset").apply { addSuppressed(missing) }
        assertNull(MissingInService.find(dropped))
        assertEquals("SOURCE_DOWN", SourceErrors.outcome(SourceErrors.toStatus(dropped, 1)))
        val memory = OutOfMemoryError("Java heap space").apply { addSuppressed(missing) }
        assertEquals(Status.Code.INTERNAL, SourceErrors.toStatus(memory, 1).status.code)
    }

    // A static initialiser's Error is thrown as it is the first time. Later the JVM only keeps its
    // text, in an ExceptionInInitializerError without a cause.
    private fun again(first: String) =
        NoClassDefFoundError("Could not initialize class a.B").apply {
            initCause(ExceptionInInitializerError("Exception $first [in thread \"DefaultDispatcher-worker-1\"]"))
        }

    @Test
    fun `a class that failed to initialise names what it failed on`() {
        val cases =
            mapOf(
                "java.lang.NoSuchMethodError: 'void android.x.Z.a()'" to "android.x.Z.a()",
                "java.lang.NoSuchFieldError: Class android.x.Z does not have member field 'int f'" to "android.x.Z.f",
                "java.lang.NoClassDefFoundError: android/x/Z" to "android.x.Z",
                "java.lang.IllegalStateException: no" to null,
                "java.lang.NoClassDefFoundError: Could not initialize class a.C" to null,
            )
        for ((first, name) in cases) assertEquals(name, MissingInService.find(again(first)), first)
        assertNull(MissingInService.find(NoClassDefFoundError("Could not initialize class a.B")))
    }

    @Test
    fun `a class missing from the service itself isn't the extension's need`() {
        val own =
            listOf(
                NoClassDefFoundError("panelarr/mihonsource/network/Gone"),
                NoSuchMethodError("'void panelarr.mihonsource.network.Gone.a()'"),
                NoSuchFieldError("Class panelarr.mihonsource.Gone does not have member field 'int f'"),
                again("java.lang.NoClassDefFoundError: panelarr/mihonsource/Gone"),
            )
        for (error in own) {
            assertNull(MissingInService.find(error), error.toString())
            val events = logged { assertEquals(Status.Code.INTERNAL, SourceErrors.toStatus(error, 1).status.code) }
            assertNotNull(events.single().throwableProxy, "the stack stays in the log")
        }
    }

    @Test
    fun `one warning for each missing thing, however often it's called`() {
        val events =
            logged {
                repeat(3) { SourceErrors.toStatus(NoSuchMethodError("'void android.x.Once.a()'"), 1) }
                SourceErrors.toStatus(NoSuchMethodError("'void android.x.Once.b()'"), 1)
            }
        val warnings = events.filter { it.level == Level.WARN }.map { it.formattedMessage }
        assertEquals(
            listOf("a", "b").map { "Source 1 needs something the service doesn't have: android.x.Once.$it()" },
            warnings,
        )
    }

    private fun logged(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(SourceErrors::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list
    }
}
