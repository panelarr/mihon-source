// SPDX-License-Identifier: GPL-3.0-or-later

package android.content.res;

import android.os.LocaleList;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Android's Configuration. A new instance from {@link Resources#getConfiguration()} describes a
 * phone held upright, in day mode, in the language of this process.
 */
public final class Configuration {
    public static final int ORIENTATION_UNDEFINED = 0;
    public static final int ORIENTATION_PORTRAIT = 1;
    public static final int ORIENTATION_LANDSCAPE = 2;

    public static final int UI_MODE_TYPE_MASK = 0x0f;
    public static final int UI_MODE_TYPE_UNDEFINED = 0;
    public static final int UI_MODE_TYPE_NORMAL = 1;
    public static final int UI_MODE_TYPE_DESK = 2;
    public static final int UI_MODE_TYPE_CAR = 3;
    public static final int UI_MODE_TYPE_TELEVISION = 4;
    public static final int UI_MODE_TYPE_APPLIANCE = 5;
    public static final int UI_MODE_TYPE_WATCH = 6;
    public static final int UI_MODE_TYPE_VR_HEADSET = 7;
    public static final int UI_MODE_NIGHT_MASK = 0x30;
    public static final int UI_MODE_NIGHT_UNDEFINED = 0;
    public static final int UI_MODE_NIGHT_NO = 0x10;
    public static final int UI_MODE_NIGHT_YES = 0x20;

    public static final int SCREENLAYOUT_SIZE_MASK = 0x0f;
    public static final int SCREENLAYOUT_SIZE_UNDEFINED = 0;
    public static final int SCREENLAYOUT_SIZE_SMALL = 1;
    public static final int SCREENLAYOUT_SIZE_NORMAL = 2;
    public static final int SCREENLAYOUT_SIZE_LARGE = 3;
    public static final int SCREENLAYOUT_SIZE_XLARGE = 4;
    public static final int SCREENLAYOUT_LONG_MASK = 0x30;
    public static final int SCREENLAYOUT_LONG_NO = 0x10;
    public static final int SCREENLAYOUT_LONG_YES = 0x20;
    public static final int SCREENLAYOUT_LAYOUTDIR_MASK = 0xc0;
    public static final int SCREENLAYOUT_LAYOUTDIR_LTR = 0x40;
    public static final int SCREENLAYOUT_LAYOUTDIR_RTL = 0x80;

    public static final int TOUCHSCREEN_FINGER = 3;
    public static final int KEYBOARD_NOKEYS = 1;
    public static final int KEYBOARDHIDDEN_NO = 1;
    public static final int HARDKEYBOARDHIDDEN_YES = 2;
    public static final int NAVIGATION_NONAV = 1;
    public static final int NAVIGATIONHIDDEN_YES = 2;

    private static final Set<String> RIGHT_TO_LEFT = Set.of("ar", "ckb", "dv", "fa", "he", "iw", "ji", "ps", "ug", "ur", "yi");

    public float fontScale;
    public int mcc;
    public int mnc;
    public int touchscreen;
    public int keyboard;
    public int keyboardHidden;
    public int hardKeyboardHidden;
    public int navigation;
    public int navigationHidden;
    public int orientation;
    public int screenLayout;
    public int uiMode;
    public int screenWidthDp;
    public int screenHeightDp;
    public int smallestScreenWidthDp;
    public int densityDpi;
    public int colorMode;

    /** The first of {@link #getLocales()}, which older code reads directly. */
    public Locale locale;

    private LocaleList locales = LocaleList.getEmptyLocaleList();

    public Configuration() {
        setToDefaults();
    }

    public Configuration(Configuration o) {
        setTo(o);
    }

    /** The host's configuration, matching the screen of its {@link android.util.DisplayMetrics}. */
    static Configuration phone(int widthDp, int heightDp, int densityDpi) {
        Configuration c = new Configuration();
        c.touchscreen = TOUCHSCREEN_FINGER;
        c.keyboard = KEYBOARD_NOKEYS;
        c.keyboardHidden = KEYBOARDHIDDEN_NO;
        c.hardKeyboardHidden = HARDKEYBOARDHIDDEN_YES;
        c.navigation = NAVIGATION_NONAV;
        c.navigationHidden = NAVIGATIONHIDDEN_YES;
        c.orientation = ORIENTATION_PORTRAIT;
        c.screenLayout = SCREENLAYOUT_SIZE_NORMAL | SCREENLAYOUT_LONG_YES;
        c.uiMode = UI_MODE_TYPE_NORMAL | UI_MODE_NIGHT_NO;
        c.screenWidthDp = widthDp;
        c.screenHeightDp = heightDp;
        c.smallestScreenWidthDp = widthDp;
        c.densityDpi = densityDpi;
        c.setLocales(LocaleList.getDefault());
        return c;
    }

    public void setTo(Configuration o) {
        fontScale = o.fontScale;
        mcc = o.mcc;
        mnc = o.mnc;
        touchscreen = o.touchscreen;
        keyboard = o.keyboard;
        keyboardHidden = o.keyboardHidden;
        hardKeyboardHidden = o.hardKeyboardHidden;
        navigation = o.navigation;
        navigationHidden = o.navigationHidden;
        orientation = o.orientation;
        screenLayout = o.screenLayout;
        uiMode = o.uiMode;
        screenWidthDp = o.screenWidthDp;
        screenHeightDp = o.screenHeightDp;
        smallestScreenWidthDp = o.smallestScreenWidthDp;
        densityDpi = o.densityDpi;
        colorMode = o.colorMode;
        locale = o.locale;
        locales = o.locales;
    }

    public void setToDefaults() {
        fontScale = 1f;
        mcc = 0;
        mnc = 0;
        touchscreen = 0;
        keyboard = 0;
        keyboardHidden = 0;
        hardKeyboardHidden = 0;
        navigation = 0;
        navigationHidden = 0;
        orientation = 0;
        screenLayout = 0;
        uiMode = 0;
        screenWidthDp = 0;
        screenHeightDp = 0;
        smallestScreenWidthDp = 0;
        densityDpi = 0;
        colorMode = 0;
        locale = null;
        locales = LocaleList.getEmptyLocaleList();
    }

    public LocaleList getLocales() {
        // Code that assigns the field directly expects the list to follow.
        if (locale != null && !locale.equals(locales.get(0))) locales = new LocaleList(locale);
        return locales;
    }

    public void setLocales(LocaleList list) {
        locales = list == null ? LocaleList.getEmptyLocaleList() : list;
        locale = locales.get(0);
        setLayoutDirection(locale);
    }

    public void setLocale(Locale loc) {
        setLocales(loc == null ? LocaleList.getEmptyLocaleList() : new LocaleList(loc));
    }

    public void setLayoutDirection(Locale loc) {
        boolean rtl = loc != null && RIGHT_TO_LEFT.contains(loc.getLanguage());
        screenLayout = (screenLayout & ~SCREENLAYOUT_LAYOUTDIR_MASK) | (rtl ? SCREENLAYOUT_LAYOUTDIR_RTL : SCREENLAYOUT_LAYOUTDIR_LTR);
    }

    /** View.LAYOUT_DIRECTION_LTR (0) or View.LAYOUT_DIRECTION_RTL (1). */
    public int getLayoutDirection() {
        return (screenLayout & SCREENLAYOUT_LAYOUTDIR_MASK) == SCREENLAYOUT_LAYOUTDIR_RTL ? 1 : 0;
    }

    public boolean isNightModeActive() {
        return (uiMode & UI_MODE_NIGHT_MASK) == UI_MODE_NIGHT_YES;
    }

    public boolean isScreenRound() {
        return false;
    }

    public boolean isLayoutSizeAtLeast(int size) {
        int current = screenLayout & SCREENLAYOUT_SIZE_MASK;
        return current != SCREENLAYOUT_SIZE_UNDEFINED && current >= size;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof Configuration)) return false;
        Configuration o = (Configuration) other;
        return fontScale == o.fontScale
                && mcc == o.mcc
                && mnc == o.mnc
                && touchscreen == o.touchscreen
                && keyboard == o.keyboard
                && keyboardHidden == o.keyboardHidden
                && hardKeyboardHidden == o.hardKeyboardHidden
                && navigation == o.navigation
                && navigationHidden == o.navigationHidden
                && orientation == o.orientation
                && screenLayout == o.screenLayout
                && uiMode == o.uiMode
                && screenWidthDp == o.screenWidthDp
                && screenHeightDp == o.screenHeightDp
                && smallestScreenWidthDp == o.smallestScreenWidthDp
                && densityDpi == o.densityDpi
                && colorMode == o.colorMode
                && getLocales().equals(o.getLocales());
    }

    @Override
    public int hashCode() {
        return Objects.hash(getLocales(), uiMode, orientation, screenLayout, screenWidthDp, screenHeightDp, densityDpi);
    }

    @Override
    public String toString() {
        return "Configuration{" + getLocales() + " " + screenWidthDp + "x" + screenHeightDp + "dp uiMode=" + uiMode + "}";
    }
}
