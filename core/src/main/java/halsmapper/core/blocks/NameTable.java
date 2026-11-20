package halsmapper.core.blocks;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Runtime ids to stable keys, for fluids and environments. Id 0 is "none". */
public final class NameTable {
    private final List<String> keys = new ArrayList<>();
    private final Map<String, Integer> ids = new HashMap<>();

    public NameTable() {
        add("none");
    }

    /** Adds a key at the next id and returns that id; returns the existing id for a known key. */
    public int add(String key) {
        Integer have = ids.get(key);
        if (have != null) return have;
        keys.add(key);
        ids.put(key, keys.size() - 1);
        return keys.size() - 1;
    }

    /** Sets a key at a given id (the game's own number). */
    public void put(int id, String key) {
        while (keys.size() <= id) keys.add(null);
        keys.set(id, key);
        ids.put(key, id);
    }

    /** A stable hash of an id's key (ids change between boots; keys don't). 0 for id 0, "none". */
    public int keyHash(int id) {
        return id == 0 ? 0 : halsmapper.core.util.Hash64.of(key(id));
    }

    public String key(int id) {
        if (id < 0 || id >= keys.size() || keys.get(id) == null) return "?" + id;
        return keys.get(id);
    }

    /** -1 when unknown. */
    public int id(String key) {
        Integer i = ids.get(key);
        return i == null ? -1 : i;
    }

    public int size() {
        return keys.size();
    }
}
