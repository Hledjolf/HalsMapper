package halsmapper.core.describe;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Block key patterns to values, as {@code eyecatch.json} and {@code materials.json} use them: {@code *} stands for any
 * text, and of the patterns that match a key, the one with the most other characters wins (then the first by text).
 * A state variant's key ({@code *Furniture_Chest_State_Open}) is matched without its leading stars.
 */
final class Globs<T> {
    private final Map<String, T> exact = new HashMap<>();
    private final List<String> patterns = new ArrayList<>();
    private final Map<String, T> values = new HashMap<>();
    private final Map<String, T> found = new HashMap<>();
    private final Map<String, Boolean> looked = new HashMap<>();

    void put(String pattern, T value) {
        if (pattern.indexOf('*') < 0) {
            exact.put(pattern, value);
        } else {
            if (!values.containsKey(pattern)) patterns.add(pattern);
            values.put(pattern, value);
            patterns.sort((a, b) -> {
                int c = Integer.compare(letters(b), letters(a));
                return c != 0 ? c : a.compareTo(b);
            });
        }
        found.clear();
        looked.clear();
    }

    private static int letters(String p) {
        int n = 0;
        for (int i = 0; i < p.length(); i++) if (p.charAt(i) != '*') n++;
        return n;
    }

    /** Null when nothing matches. */
    synchronized T get(String key) {
        if (looked.containsKey(key)) return found.get(key);
        int i = 0;
        while (i < key.length() && key.charAt(i) == '*') i++;
        String k = key.substring(i);
        T v = exact.get(k);
        if (v == null) {
            for (String p : patterns) {
                if (matches(p, k)) {
                    v = values.get(p);
                    break;
                }
            }
        }
        looked.put(key, true);
        found.put(key, v);
        return v;
    }

    static boolean matches(String pattern, String s) {
        int p = 0, i = 0, star = -1, mark = 0;
        while (i < s.length()) {
            if (p < pattern.length() && pattern.charAt(p) == '*') {
                star = p++;
                mark = i;
            } else if (p < pattern.length() && pattern.charAt(p) == s.charAt(i)) {
                p++;
                i++;
            } else if (star >= 0) {
                p = star + 1;
                i = ++mark;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') p++;
        return p == pattern.length();
    }
}
