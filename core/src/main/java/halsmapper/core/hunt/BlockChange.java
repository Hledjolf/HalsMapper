package halsmapper.core.hunt;

import halsmapper.core.geom.Pos;
import halsmapper.core.json.Json;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One block the adapter sets for a hunt: where, what to put, and what was there (for cleanup). Purposes:
 * {@code chest}, {@code floor} (the block over a buried chest), {@code mark} (Medium's mark).
 */
public final class BlockChange {
    public final Pos pos;
    public final String key;
    public final String before;
    public final String purpose;

    public BlockChange(Pos pos, String key, String before, String purpose) {
        this.pos = pos;
        this.key = key;
        this.before = before;
        this.purpose = purpose;
    }

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pos", Hunt.pos(pos));
        m.put("key", key);
        m.put("before", before);
        m.put("purpose", purpose);
        return m;
    }

    public static BlockChange fromJson(Object o) {
        Map<String, Object> m = Json.obj(o);
        if (m == null) return null;
        return new BlockChange(Hunt.pos(m.get("pos")), Json.str(m, "key", null), Json.str(m, "before", null), Json.str(m, "purpose", null));
    }

    @Override
    public String toString() {
        return purpose + " " + key + "@" + pos + " (was " + before + ")";
    }
}
