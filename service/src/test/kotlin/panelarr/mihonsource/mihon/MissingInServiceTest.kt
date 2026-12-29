// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.mihon

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun `looks through causes and suppressed errors`() {
        val missing = NoClassDefFoundError("android/x/Z")
        assertEquals("android.x.Z", MissingInService.find(RuntimeException(missing)))
        val canceled = IOException("canceled due to $missing").apply { addSuppressed(missing) }
        assertEquals("android.x.Z", MissingInService.find(IOException("canceled", canceled)))
    }

    @Test
    fun `a class that failed to initialise is there, unless what it failed on is missing`() {
        val again = NoClassDefFoundError("Could not initialize class a.B")
        assertNull(MissingInService.find(again))
        again.initCause(ExceptionInInitializerError(NoSuchMethodError("'void android.x.Z.a()'")))
        assertEquals("android.x.Z.a()", MissingInService.find(again))
        assertNull(MissingInService.find(IllegalStateException("no")))
    }
}
