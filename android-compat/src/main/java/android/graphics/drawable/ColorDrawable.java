// SPDX-License-Identifier: GPL-3.0-or-later

package android.graphics.drawable;

/** Android's ColorDrawable, which extensions give the window of a dialog as its background. */
public class ColorDrawable extends Drawable {
    private int color;

    public ColorDrawable() {}

    public ColorDrawable(int color) {
        this.color = color;
    }

    public int getColor() {
        return color;
    }

    public void setColor(int color) {
        this.color = color;
    }
}
