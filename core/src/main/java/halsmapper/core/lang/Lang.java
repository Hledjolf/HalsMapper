package halsmapper.core.lang;

import halsmapper.core.json.Json;

import java.util.HashMap;
import java.util.Map;

/**
 * Words from language files (design README decision 9): flat JSON objects of key to template, merged in the
 * order loaded (a later file overrides a key). Templates fill {@code {slot}} from the arguments, and
 * {@code {slot|plural}} with the slot's plural. No regex: a small hand parser.
 *
 * <p>Plurals: the key {@code plural.<word>} if the files have it (lower-case), else English rules (-s, -es,
 * consonant + y to -ies). A missing key answers the key itself in brackets, so a gap shows in the text
 * instead of crashing.
 *
 * <p>Files live under {@code halsmapper/lang/<lang>/<area>.json} in core's resources, one per area, so parts
 * of the mod add their words without editing a shared file. The adapter loads every file in a folder, in name
 * order.
 */
public final class Lang {
    private final String lang;
    private final Map<String, String> templates = new HashMap<>();

    public Lang(String lang) {
        this.lang = lang;
    }

    public String lang() {
        return lang;
    }

    /** Merges one file's JSON text. Values that aren't text are refused. */
    public Lang load(String jsonText) {
        Map<String, Object> m = Json.parseObject(jsonText);
        for (Map.Entry<String, Object> e : m.entrySet()) {
            if (!(e.getValue() instanceof String)) {
                throw new Json.ParseException("language key " + e.getKey() + " is not text");
            }
            templates.put(e.getKey(), (String) e.getValue());
        }
        return this;
    }

    public Lang put(String key, String template) {
        templates.put(key, template);
        return this;
    }

    public boolean has(String key) {
        return templates.containsKey(key);
    }

    /** The raw template, or null. */
    public String template(String key) {
        return templates.get(key);
    }

    /** Fills a template; args are slot name, value pairs. */
    public String get(String key, Object... args) {
        String t = templates.get(key);
        if (t == null) return "[" + key + "]";
        return fill(t, args);
    }

    /** Fills any template text with name/value pairs. */
    public String fill(String t, Object... args) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < t.length()) {
            char c = t.charAt(i);
            if (c != '{') {
                out.append(c);
                i++;
                continue;
            }
            int end = t.indexOf('}', i);
            if (end < 0) {
                out.append(t, i, t.length());
                break;
            }
            String slot = t.substring(i + 1, end);
            String mod = null;
            int bar = slot.indexOf('|');
            if (bar >= 0) {
                mod = slot.substring(bar + 1);
                slot = slot.substring(0, bar);
            }
            String v = lookup(slot, args);
            if (v == null) {
                out.append('{').append(slot).append('}');
            } else if ("plural".equals(mod)) {
                out.append(plural(v));
            } else if ("cap".equals(mod)) {
                out.append(capitalize(v));
            } else {
                out.append(v);
            }
            i = end + 1;
        }
        return out.toString();
    }

    private static String lookup(String slot, Object[] args) {
        for (int k = 0; k + 1 < args.length; k += 2) {
            if (slot.equals(args[k])) return args[k + 1] == null ? "" : String.valueOf(args[k + 1]);
        }
        return null;
    }

    public String plural(String word) {
        String over = templates.get("plural." + word.toLowerCase(java.util.Locale.ROOT));
        if (over != null) return over;
        if (word.isEmpty()) return word;
        // Pluralize the last word of a phrase ("copper ore" -> "copper ores").
        String lower = word.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith("s") || lower.endsWith("x") || lower.endsWith("z") || lower.endsWith("ch") || lower.endsWith("sh")) {
            return word + "es";
        }
        if (lower.endsWith("y") && word.length() > 1 && "aeiou".indexOf(lower.charAt(lower.length() - 2)) < 0) {
            return word.substring(0, word.length() - 1) + "ies";
        }
        return word + "s";
    }

    public static String capitalize(String s) {
        if (s.isEmpty()) return s;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** Joins items as "a", "a and b", "a, b and c", using {@code list.and} if present. */
    public String list(java.util.List<String> items) {
        String and = has("list.and") ? template("list.and") : " and ";
        String comma = has("list.comma") ? template("list.comma") : ", ";
        if (items.isEmpty()) return "";
        if (items.size() == 1) return items.get(0);
        StringBuilder b = new StringBuilder();
        for (int k = 0; k < items.size(); k++) {
            if (k > 0) b.append(k == items.size() - 1 ? and : comma);
            b.append(items.get(k));
        }
        return b.toString();
    }
}
