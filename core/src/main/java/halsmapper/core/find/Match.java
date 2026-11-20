package halsmapper.core.find;

import halsmapper.core.blocks.BlockClass;

import java.util.Locale;

/**
 * How a finder's {@code what} matches a key: {@code any}; the exact key; a class id ({@code container}) or
 * {@code class:<id>}; an id prefix ending at an underscore ({@code Ore_Copper} matches {@code Ore_Copper_Stone},
 * contract §5a); or a whole word of the key, case ignored, words being the parts between underscores
 * ({@code copper} matches {@code Ore_Copper_Stone}, {@code water} matches {@code Fluid_Water}).
 */
public final class Match {
    private Match() {}

    public static boolean any(String what) {
        return "any".equals(what);
    }

    public static boolean key(String what, String key, BlockClass cls) {
        if (any(what) || what.equals(key)) return true;
        String w = what.startsWith("class:") ? what.substring(6) : what;
        if (cls != null && cls.id().equals(w)) return true;
        if (what.startsWith("class:")) return false;
        if (prefix(w, key)) return true;
        return word(w, key);
    }

    /** True when {@code key} starts with {@code w} followed by an underscore (case matters, as in game ids). */
    public static boolean prefix(String w, String key) {
        return key.length() > w.length() && key.startsWith(w) && key.charAt(w.length()) == '_';
    }

    /** True when {@code w} is one of the key's underscore-separated words (case ignored). */
    public static boolean word(String w, String key) {
        String lw = w.toLowerCase(Locale.ROOT), lk = key.toLowerCase(Locale.ROOT);
        int from = 0;
        while (from <= lk.length()) {
            int end = lk.indexOf('_', from);
            if (end < 0) end = lk.length();
            if (end - from == lw.length() && lk.startsWith(lw, from)) return true;
            from = end + 1;
        }
        return false;
    }
}
