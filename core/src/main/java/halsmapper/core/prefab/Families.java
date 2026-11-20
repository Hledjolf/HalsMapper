package halsmapper.core.prefab;

import halsmapper.core.json.Json;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Prefab families ({@code prefabfamilies.json}, V1.0 §3.6). A prefab's family is the first two folders of its
 * name ({@code Mineshaft/Dry/Corridor_01} is in {@code Mineshaft/Dry}); a name with one folder is its own
 * family. Whether a family is searched comes from rules by folder prefix: the longest rule whose prefix matches
 * the name at a folder boundary wins, and names no rule covers follow {@code defaultEnabled}.
 *
 * <p>The shipped file is loaded first; an operator's file is loaded on top and replaces rules with the same
 * prefix.
 */
public final class Families {
    private final TreeMap<String, Boolean> rules = new TreeMap<>();
    private boolean defaultEnabled = true;

    /** Merges one file's JSON text. Bad entries are skipped and counted in the result, never fatal. */
    public int load(String jsonText) {
        Map<String, Object> m = Json.parseObject(jsonText);
        if (m.get("defaultEnabled") instanceof Boolean) defaultEnabled = (Boolean) m.get("defaultEnabled");
        int bad = 0;
        List<Object> fams = Json.arr(m.get("families"));
        if (fams == null) return 0;
        for (Object o : fams) {
            Map<String, Object> f = Json.obj(o);
            String prefix = f == null ? null : Json.str(f, "prefix", null);
            if (prefix == null || prefix.isEmpty() || !(f.get("enabled") instanceof Boolean)) {
                bad++;
                continue;
            }
            rules.put(trimSlashes(prefix), (Boolean) f.get("enabled"));
        }
        return bad;
    }

    /** Sets one rule (operator override). */
    public Families set(String prefix, boolean enabled) {
        rules.put(trimSlashes(prefix), enabled);
        return this;
    }

    public Families setDefaultEnabled(boolean on) {
        defaultEnabled = on;
        return this;
    }

    private static String trimSlashes(String s) {
        int a = 0, b = s.length();
        while (a < b && s.charAt(a) == '/') a++;
        while (b > a && s.charAt(b - 1) == '/') b--;
        return s.substring(a, b);
    }

    /** True when {@code prefix} names {@code name} or a folder that holds it. */
    public static boolean underPrefix(String name, String prefix) {
        if (name == null) return false;
        if (prefix.isEmpty()) return true;
        if (!name.startsWith(prefix)) return false;
        return name.length() == prefix.length() || name.charAt(prefix.length()) == '/';
    }

    /** The family of a prefab name: its first two folders. */
    public static String familyOf(String prefabName) {
        int first = prefabName.indexOf('/');
        if (first < 0) return prefabName;
        int second = prefabName.indexOf('/', first + 1);
        if (second < 0) return prefabName.substring(0, first);
        return prefabName.substring(0, second);
    }

    /** Whether prefabs with this name (or a family or folder prefix) are searched. */
    public boolean enabled(String name) {
        String best = null;
        for (String p : rules.keySet()) {
            if (underPrefix(name, p) && (best == null || p.length() > best.length())) best = p;
        }
        return best == null ? defaultEnabled : rules.get(best);
    }
}
