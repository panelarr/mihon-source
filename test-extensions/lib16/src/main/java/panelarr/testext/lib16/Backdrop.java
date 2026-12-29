// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.testext.lib16;

import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;

/**
 * As a helper that shows a dialog has it: a ColorDrawable passed where a Drawable is expected. The
 * JVM needs both classes to verify this class, even when nothing shows the dialog. In Java, as
 * Kotlin adds a cast that would hide that.
 */
public final class Backdrop {
    private Backdrop() {}

    public static String describe() {
        return "no dialog";
    }

    static void show() {
        paint(new ColorDrawable(0xff000000));
    }

    static void paint(Drawable background) {}
}
