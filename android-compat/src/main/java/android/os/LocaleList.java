// SPDX-License-Identifier: GPL-3.0-or-later

package android.os;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

/** Android's LocaleList: an ordered list of locales without duplicates. */
public final class LocaleList {
    private static final LocaleList EMPTY = new LocaleList();

    private final List<Locale> locales;

    public LocaleList(Locale... list) {
        LinkedHashSet<Locale> unique = new LinkedHashSet<>();
        for (Locale locale : list) {
            if (locale == null) throw new NullPointerException("a locale in the list is null");
            unique.add(locale);
        }
        locales = new ArrayList<>(unique);
    }

    /** The process's locale, the one language this host speaks. */
    public static LocaleList getDefault() {
        return new LocaleList(Locale.getDefault());
    }

    public static LocaleList getAdjustedDefault() {
        return getDefault();
    }

    public static LocaleList getEmptyLocaleList() {
        return EMPTY;
    }

    public static LocaleList forLanguageTags(String list) {
        if (list == null || list.isEmpty()) return EMPTY;
        String[] tags = list.split(",");
        Locale[] parsed = new Locale[tags.length];
        for (int i = 0; i < tags.length; i++) parsed[i] = Locale.forLanguageTag(tags[i].trim());
        return new LocaleList(parsed);
    }

    /** The locale at the index, or null when there is none. */
    public Locale get(int index) {
        return index >= 0 && index < locales.size() ? locales.get(index) : null;
    }

    public int size() {
        return locales.size();
    }

    public boolean isEmpty() {
        return locales.isEmpty();
    }

    public int indexOf(Locale locale) {
        return locales.indexOf(locale);
    }

    /** The first of these locales whose language is one of the supported tags, else the first. */
    public Locale getFirstMatch(String[] supportedLocales) {
        for (Locale locale : locales) {
            for (String tag : supportedLocales) {
                if (Locale.forLanguageTag(tag).getLanguage().equals(locale.getLanguage())) return locale;
            }
        }
        return get(0);
    }

    public String toLanguageTags() {
        StringJoiner tags = new StringJoiner(",");
        for (Locale locale : locales) tags.add(locale.toLanguageTag());
        return tags.toString();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof LocaleList && locales.equals(((LocaleList) other).locales);
    }

    @Override
    public int hashCode() {
        return locales.hashCode();
    }

    @Override
    public String toString() {
        return "[" + toLanguageTags() + "]";
    }
}
