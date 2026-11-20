package halsmapper.core.inventory;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.json.Json;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code blockclasses.json} and other mods' {@code halsmapper.blockclasses.json} sidecars (design V1.0 §2.3,
 * README §7): block key to class, plus the two movement columns of V1.1 §1.
 *
 * <pre>
 * { "schema": 1, "blocks": {
 *     "Rock_Stone": "stone",
 *     "Furniture_Village_Door": { "class": "built", "door": true },
 *     "Mymod_Glowcap": { "class": "plant", "blocksMovement": false, "name": "Glowcap" },
 *     "Rock_Magma_Cooled": { "class": "stone", "fromFluid": true } } }
 * </pre>
 * {@code fromFluid}: a block a fluid becomes by itself (lava cooling, water freezing); Detect New Construction
 * counts it as natural change where a fluid is or was ({@link BlockInfo#fromFluid}).
 * A plain string is the class with that class's defaults ({@link #defaultBlocksMovement},
 * {@link #defaultStructural}). Sidecar content is untrusted: a malformed entry or an unknown class is skipped
 * with a warning, never fatal. Later files override earlier ones key by key.
 */
public final class BlockClasses {
    public static final class Entry {
        public final BlockClass cls;
        public final boolean blocksMovement;
        public final boolean structural;
        /** Doors, gates, trapdoors (V1.1 §1). */
        public final boolean door;
        /** Display name override; null to use the game's. */
        public final String name;
        /** A block a fluid becomes by itself ({@link BlockInfo#fromFluid}). */
        public final boolean fromFluid;

        public Entry(BlockClass cls, boolean blocksMovement, boolean structural, String name) {
            this(cls, blocksMovement, structural, false, name);
        }

        /** The file set {@code blocksMovement} itself (object form), rather than taking the class default. */
        public final boolean explicitMovement;

        public Entry(BlockClass cls, boolean blocksMovement, boolean structural, boolean door, String name) {
            this(cls, blocksMovement, structural, door, name, false);
        }

        public Entry(BlockClass cls, boolean blocksMovement, boolean structural, boolean door, String name, boolean explicitMovement) {
            this(cls, blocksMovement, structural, door, name, explicitMovement, false);
        }

        public Entry(BlockClass cls, boolean blocksMovement, boolean structural, boolean door, String name, boolean explicitMovement,
                     boolean fromFluid) {
            this.fromFluid = fromFluid;
            this.explicitMovement = explicitMovement;
            this.door = door;
            this.cls = cls;
            this.blocksMovement = blocksMovement;
            this.structural = structural;
            this.name = name;
        }
    }

    private final Map<String, Entry> entries = new HashMap<>();

    public static boolean defaultBlocksMovement(BlockClass c) {
        switch (c) {
            case AIR:
            case PLANT:
            case CROP:
            case LIGHT:
            case FLUID:
            case FIRE:
                return false;
            default:
                return true;
        }
    }

    public static boolean defaultStructural(BlockClass c) {
        return c == BlockClass.BUILT;
    }

    public int size() {
        return entries.size();
    }

    public Entry get(String key) {
        return entries.get(key);
    }

    /**
     * Merges one file. Returns the warnings (empty when all was well). A file that isn't valid JSON, or has no
     * {@code blocks} object, is one warning and changes nothing.
     */
    public List<String> merge(String jsonText, String source) {
        List<String> warnings = new ArrayList<>();
        Map<String, Object> root;
        try {
            root = Json.parseObject(jsonText);
        } catch (Json.ParseException e) {
            warnings.add(source + ": " + e.getMessage());
            return warnings;
        }
        Map<String, Object> blocks = Json.obj(root.get("blocks"));
        if (blocks == null) {
            warnings.add(source + ": no \"blocks\" object");
            return warnings;
        }
        for (Map.Entry<String, Object> e : blocks.entrySet()) {
            String key = e.getKey();
            Object v = e.getValue();
            if (key.isEmpty()) {
                warnings.add(source + ": empty block key");
                continue;
            }
            if (v instanceof String) {
                BlockClass c = BlockClass.byId((String) v);
                if (c == null) {
                    warnings.add(source + ": " + key + ": unknown class " + v);
                    continue;
                }
                entries.put(key, new Entry(c, defaultBlocksMovement(c), defaultStructural(c), null));
                continue;
            }
            Map<String, Object> o = Json.obj(v);
            if (o == null) {
                warnings.add(source + ": " + key + ": expected a class name or an object");
                continue;
            }
            BlockClass c = o.get("class") instanceof String ? BlockClass.byId((String) o.get("class")) : null;
            if (c == null) {
                warnings.add(source + ": " + key + ": unknown or missing class");
                continue;
            }
            Object mv = o.get("blocksMovement"), st = o.get("structural"), dr = o.get("door"), nm = o.get("name"), ff = o.get("fromFluid");
            if ((mv != null && !(mv instanceof Boolean)) || (st != null && !(st instanceof Boolean))
                || (dr != null && !(dr instanceof Boolean)) || (nm != null && !(nm instanceof String))
                || (ff != null && !(ff instanceof Boolean))) {
                warnings.add(source + ": " + key + ": blocksMovement, structural, door and fromFluid must be true/false, name text");
                continue;
            }
            entries.put(key, new Entry(c,
                mv == null ? defaultBlocksMovement(c) : (Boolean) mv,
                st == null ? defaultStructural(c) : (Boolean) st,
                dr != null && (Boolean) dr,
                (String) nm,
                mv != null,
                ff != null && (Boolean) ff));
        }
        return warnings;
    }

    /**
     * The {@link BlockInfo} for a game block. Unknown keys are class OTHER (still counted, §2.3), blocking
     * movement as the game says ({@code gameSolid}).
     */
    public BlockInfo info(int id, String key, String gameDisplayName, boolean gameSolid) {
        Entry e = entries.get(key);
        if (e == null) return new BlockInfo(id, key, gameDisplayName, BlockClass.OTHER, gameSolid, false);
        return new BlockInfo(id, key, e.name != null ? e.name : gameDisplayName, e.cls, e.blocksMovement, e.structural, e.door, e.fromFluid);
    }

    /**
     * As {@link #info}, with the game's own solidity as the base (probe P1, HM-005): {@code blocksMovement} comes
     * from {@code gameSolid} unless the entry sets it explicitly (the object form), which then wins. Class,
     * structural, door and name come from the entry found under {@code lookupKey} (a state variant's base block),
     * or class OTHER when there's none.
     */
    public BlockInfo infoGameFirst(int id, String key, String lookupKey, String gameDisplayName, boolean gameSolid) {
        Entry e = entries.get(lookupKey);
        if (e == null) return new BlockInfo(id, key, gameDisplayName, BlockClass.OTHER, gameSolid, false);
        boolean moves = e.explicitMovement ? e.blocksMovement : gameSolid;
        return new BlockInfo(id, key, e.name != null ? e.name : gameDisplayName, e.cls, moves, e.structural, e.door, e.fromFluid);
    }
}
