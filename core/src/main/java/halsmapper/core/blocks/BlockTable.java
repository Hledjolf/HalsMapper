package halsmapper.core.blocks;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Runtime block ids to {@link BlockInfo}. Filled by the adapter at start (or by tests). Unknown ids answer
 * {@link #unknown()}: class OTHER, blocking movement.
 */
public final class BlockTable {
    private final List<BlockInfo> byId = new ArrayList<>();
    private final Map<String, BlockInfo> byKey = new HashMap<>();
    private final BlockInfo unknown = new BlockInfo(-1, "?", "?", BlockClass.OTHER, true, false);

    public BlockTable add(BlockInfo b) {
        while (byId.size() <= b.id) byId.add(null);
        byId.set(b.id, b);
        byKey.put(b.key, b);
        keyHashes = null;
        return this;
    }

    private int[] keyHashes;

    /**
     * Per id, a stable hash of the block's key ({@link halsmapper.core.util.Hash64#of}). Runtime ids change between
     * server boots (probe P13, HM-010), so every stored content hash is over these, never over ids. Built once per
     * table and rebuilt after a change.
     */
    public int[] keyHashes() {
        int[] h = keyHashes;
        if (h == null || h.length != byId.size()) {
            h = new int[byId.size()];
            for (int i = 0; i < h.length; i++) h[i] = halsmapper.core.util.Hash64.of(get(i).key);
            keyHashes = h;
        }
        return h;
    }

    /** The key hash of one id; ids outside the table hash as the unknown block. */
    public int keyHash(int id) {
        int[] h = keyHashes();
        return id >= 0 && id < h.length ? h[id] : halsmapper.core.util.Hash64.of(unknown.key);
    }

    /** Convenience for tests and synthetic worlds: adds at the next free id. */
    public BlockInfo add(String key, BlockClass cls, boolean blocksMovement, boolean structural) {
        BlockInfo b = new BlockInfo(byId.size(), key, key, cls, blocksMovement, structural);
        add(b);
        return b;
    }

    /** As {@link #add(String, BlockClass, boolean, boolean)}, with the door column. */
    public BlockInfo add(String key, BlockClass cls, boolean blocksMovement, boolean structural, boolean door) {
        BlockInfo b = new BlockInfo(byId.size(), key, key, cls, blocksMovement, structural, door);
        add(b);
        return b;
    }

    public BlockInfo get(int id) {
        if (id < 0 || id >= byId.size()) return unknown;
        BlockInfo b = byId.get(id);
        return b == null ? unknown : b;
    }

    /** Null when no block has this key. */
    public BlockInfo byKey(String key) {
        return byKey.get(key);
    }

    /** The id for a key; fails loudly for a key a test forgot to add. */
    public int id(String key) {
        BlockInfo b = byKey.get(key);
        if (b == null) throw new IllegalArgumentException("no block " + key);
        return b.id;
    }

    /** One past the highest id; arrays indexed by id use this size. */
    public int size() {
        return byId.size();
    }

    public BlockInfo unknown() {
        return unknown;
    }

    /**
     * A small table for synthetic worlds. Id 0 is air. Keys follow Hytale's naming but nothing depends on
     * them being real.
     */
    public static BlockTable standardTest() {
        BlockTable t = new BlockTable();
        t.add("Empty", BlockClass.AIR, false, false);
        t.add("Rock_Stone", BlockClass.STONE, true, false);
        t.add("Soil_Dirt", BlockClass.SOIL, true, false);
        t.add("Plant_Grass", BlockClass.PLANT, false, false);
        t.add("Ore_Copper_Stone", BlockClass.ORE, true, false);
        t.add("Wood_Oak_Planks", BlockClass.BUILT, true, true);
        t.add("Furniture_Torch", BlockClass.LIGHT, false, false);
        t.add("Furniture_Chest", BlockClass.CONTAINER, true, false);
        t.add("Rock_Marble", BlockClass.STONE, true, false);
        t.add("Ore_Iron_Stone", BlockClass.ORE, true, false);
        t.add("Rock_Stone_Brick", BlockClass.BUILT, true, true);
        t.add("Soil_Sand", BlockClass.SAND, true, false);
        t.add("Furniture_Bed", BlockClass.CLUTTER, true, false);
        t.add("Wood_Oak_Trunk", BlockClass.WOOD, true, false);
        t.add("Plant_Leaves_Oak", BlockClass.LEAVES, true, false);
        t.add("Furniture_Ladder", BlockClass.CLUTTER, false, false);
        return t;
    }
}
