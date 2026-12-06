package halsmapper.core.describe;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.json.Json;

import java.util.HashMap;
import java.util.Map;

/**
 * What a player notices in a place ({@code eyecatch.json}, V1.1 §4.1 and §4.3.4): weights and names for block keys,
 * patterns and block classes. Mod data: later files (other mods' sidecars) add to it or replace entries. Unknown
 * settings are refused, so a typo doesn't silently keep a default.
 */
public final class Eyecatch {
    public static final class Entry {
        /** 0: never said. 1: plain clutter. */
        public int weight = 8;
        /** What one is called; null for the block's own name. */
        public String name;
        public String plural;
        /** Never counted: "hanging moss". {@link #words}, when there are any, are said whole. */
        public boolean mass;
        public String words;
        public boolean glows;
        /** One thing can fill several cells (a coffin): cells side by side are one. */
        public boolean one;
        /** Said as being in the floor. */
        public boolean trap;
        /** Counts toward mossy walls. */
        public boolean moss;
    }

    /** A thing of this weight or less is clutter, not decoration. */
    public static final int CLUTTER_WEIGHT = 1;

    private final Globs<Entry> keys = new Globs<>();
    private final Map<String, Entry> classes = new HashMap<>();

    /** Reads a file's entries on top of these. Throws {@link Json.ParseException} on anything it doesn't know. */
    public Eyecatch load(String jsonText) {
        Map<String, Object> m = Json.parseObject(jsonText);
        for (String k : m.keySet()) {
            if (!k.equals("schema") && !k.equals("about") && !k.equals("entries")) throw new Json.ParseException("unknown eyecatch setting " + k);
        }
        Map<String, Object> entries = Json.obj(m.get("entries"));
        if (entries == null) throw new Json.ParseException("eyecatch has no entries");
        Map<String, Entry> parsed = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Object> e : entries.entrySet()) parsed.put(e.getKey(), entry(e.getKey(), Json.obj(e.getValue())));
        // Only once the whole file is good: a bad sidecar adds nothing.
        for (Map.Entry<String, Entry> e : parsed.entrySet()) {
            if (e.getKey().startsWith("class:")) classes.put(e.getKey().substring(6), e.getValue());
            else keys.put(e.getKey(), e.getValue());
        }
        return this;
    }

    private static Entry entry(String key, Map<String, Object> m) {
        if (m == null) throw new Json.ParseException("eyecatch entry " + key + " must be an object");
        Entry out = new Entry();
        for (Map.Entry<String, Object> e : m.entrySet()) {
            Object v = e.getValue();
            switch (e.getKey()) {
                case "weight":
                    if (!(v instanceof Long) || (Long) v < 0 || (Long) v > 100) throw bad(key, "weight must be a whole number from 0 to 100");
                    out.weight = (int) (long) (Long) v;
                    break;
                case "name": out.name = text(key, v); break;
                case "plural": out.plural = text(key, v); break;
                case "words": out.words = text(key, v); break;
                case "mass": out.mass = flag(key, v); break;
                case "glows": out.glows = flag(key, v); break;
                case "one": out.one = flag(key, v); break;
                case "trap": out.trap = flag(key, v); break;
                case "moss": out.moss = flag(key, v); break;
                default: throw bad(key, "unknown setting " + e.getKey());
            }
        }
        return out;
    }

    private static String text(String key, Object v) {
        if (!(v instanceof String) || ((String) v).isEmpty()) throw bad(key, "names must be text");
        return (String) v;
    }

    private static boolean flag(String key, Object v) {
        if (!(v instanceof Boolean)) throw bad(key, "must be true or false");
        return (Boolean) v;
    }

    private static Json.ParseException bad(String key, String why) {
        return new Json.ParseException("eyecatch entry " + key + ": " + why);
    }

    /** The entry for a block, or null. A key's own entry beats its class's. */
    public Entry of(BlockInfo b) {
        if (b == null) return null;
        Entry e = keys.get(b.key);
        return e != null ? e : classes.get(b.cls.id());
    }
}
