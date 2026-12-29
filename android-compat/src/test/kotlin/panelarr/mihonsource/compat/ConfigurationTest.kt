// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.compat

import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConfigurationTest {
    @Test
    fun `the configuration is a phone's in the process's language`() {
        val configuration = Resources.getSystem().configuration
        assertEquals(Locale.getDefault(), configuration.locale)
        assertEquals(Locale.getDefault(), configuration.locales[0])
        assertEquals(LocaleList.getDefault(), configuration.locales)
        assertEquals(Configuration.ORIENTATION_PORTRAIT, configuration.orientation)
        assertEquals(Configuration.UI_MODE_NIGHT_NO, configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        assertFalse(configuration.isNightModeActive)
        assertEquals(411 to 914, configuration.screenWidthDp to configuration.screenHeightDp)
        assertEquals(420, configuration.densityDpi)
        assertTrue(configuration.isLayoutSizeAtLeast(Configuration.SCREENLAYOUT_SIZE_NORMAL))
    }

    @Test
    fun `changing a configuration doesn't change what the next caller sees`() {
        val changed = Resources.getSystem().configuration
        changed.setLocale(Locale.forLanguageTag("ar-EG"))
        assertEquals(1, changed.layoutDirection)
        assertEquals("ar-EG", changed.locales.toLanguageTags())
        assertEquals(Configuration(changed), changed)
        assertEquals(Locale.getDefault(), Resources.getSystem().configuration.locale)
        // The field older code writes leads the list.
        changed.locale = Locale.FRANCE
        assertEquals(Locale.FRANCE, changed.locales[0])
    }

    @Test
    fun `locale lists keep order without duplicates`() {
        val list = LocaleList.forLanguageTags("fr-FR,en,fr-FR")
        assertEquals(2, list.size())
        assertEquals("fr-FR,en", list.toLanguageTags())
        assertEquals(Locale.ENGLISH, list.getFirstMatch(arrayOf("en-GB")))
        assertNull(list[2])
        assertTrue(LocaleList.getEmptyLocaleList().isEmpty)
    }
}
