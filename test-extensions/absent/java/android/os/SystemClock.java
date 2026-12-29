// SPDX-License-Identifier: GPL-3.0-or-later

package android.os;

/**
 * Stands in front of the service's SystemClock while test extensions compile, with members it
 * doesn't have. Never shipped.
 */
public final class SystemClock {
    public static long missingField;

    public static long missingMethod() {
        return 0;
    }
}
