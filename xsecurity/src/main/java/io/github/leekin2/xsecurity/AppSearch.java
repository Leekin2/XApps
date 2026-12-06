package io.github.leekin2.xsecurity;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** Literal search shared by the dark-mode app list. Does not change any preference value. */
final class AppSearch {
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    static boolean matches(CharSequence label, String packageName, String query) {
        String needle = normalize(query).trim();
        if (needle.isEmpty()) return true;
        String haystack = normalize(label) + " " + normalize(packageName);
        for (String word : WHITESPACE.split(needle)) {
            if (!word.isEmpty() && !haystack.contains(word)) return false;
        }
        return true;
    }

    private static String normalize(CharSequence value) {
        if (value == null || value.length() == 0) return "";
        String raw = value.toString();
        if (isAscii(raw)) return raw.toLowerCase(Locale.ROOT);
        return COMBINING_MARKS.matcher(Normalizer.normalize(raw, Normalizer.Form.NFD))
                .replaceAll("").toLowerCase(Locale.ROOT).replace('\u0131', 'i');
    }

    private static boolean isAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) >= 0x80) return false;
        }
        return true;
    }

    private AppSearch() { }
}
