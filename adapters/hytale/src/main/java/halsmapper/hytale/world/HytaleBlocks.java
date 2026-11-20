package halsmapper.hytale.world;

import com.hypixel.hytale.server.core.asset.type.item.config.Item;
import com.hypixel.hytale.server.core.modules.i18n.I18nModule;
import com.hypixel.hytale.assetstore.map.BlockTypeAssetMap;
import com.hypixel.hytale.assetstore.map.IndexedLookupTableAssetMap;
import com.hypixel.hytale.protocol.BlockMaterial;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType;
import com.hypixel.hytale.server.core.asset.type.environment.config.Environment;
import com.hypixel.hytale.server.core.asset.type.fluid.Fluid;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.blocks.NameTable;
import halsmapper.core.inventory.BlockClasses;

import java.util.List;

/**
 * The game's block, fluid and environment ids, as the core's tables. A block's runtime id is its index in the
 * block-type asset map, which is what {@code BlockSection.get} returns; its key is the asset id; air is
 * {@code BlockType.EMPTY_KEY} ("Empty", id 0). All three confirmed by probe P1 (HM-005).
 *
 * <p>Solidity (HM-005 P1): the game's material is the base ({@code Solid} blocks movement, {@code Empty} doesn't); an
 * entry in {@code blockclasses.json} or a sidecar that sets {@code blocksMovement} explicitly wins (ropes, which the
 * game calls Solid but players climb). Class, structural and door come from the files. A state variant
 * ({@code *Name_State_...}) with no entry of its own takes its base block's entry.
 */
public final class HytaleBlocks {
    public final BlockTable blocks = new BlockTable();
    public final NameTable fluids = new NameTable();
    public final NameTable environments = new NameTable();
    /** How many block types the game had when the tables were built. */
    public final int blockCount;

    private HytaleBlocks(int blockCount) {
        this.blockCount = blockCount;
    }

    /**
     * The key whose class entry applies to a game key: the key itself if the files name it, else a state variant's
     * base ({@code *Door_Oak_State_Definitions_Open} → {@code Door_Oak}), else the key.
     */
    public static String lookupKey(String key, BlockClasses classes) {
        if (classes.get(key) != null) return key;
        // State variants carry one star per nesting level ("**Bench_Furnace_State_Definitions_Tier2_State_...").
        int stars = 0;
        while (stars < key.length() && key.charAt(stars) == '*') stars++;
        String k = key.substring(stars);
        if (classes.get(k) != null) return k;
        int state = k.indexOf("_State_");
        if (state > 0) {
            String base = k.substring(0, state);
            if (classes.get(base) != null) return base;
        }
        return key;
    }

    /**
     * The block's name in the server's language: its item's translated name ("Softwood Planks"), else the key with
     * spaces for underscores. Words read better than keys in descriptions and change reports.
     */
    static String displayName(BlockType bt, String key) {
        try {
            Item item = bt.getItem();
            I18nModule i18n = I18nModule.get();
            if (item != null && item.getTranslationKey() != null && i18n != null) {
                String t = i18n.getMessage("en-US", item.getTranslationKey());
                if (t != null && !t.isEmpty() && !t.equals(item.getTranslationKey())) return t;
            }
        } catch (RuntimeException e) {
            // Fall back to the key below.
        }
        return key.replace('_', ' ');
    }

    /** The block's hitbox reaches outside its cell (a large stalactite, a tall lamp); false when unknown. */
    static boolean protrudes(BlockType bt) {
        try {
            String hb = bt.getHitboxType();
            if (hb == null) return false;
            com.hypixel.hytale.server.core.asset.type.blockhitbox.BlockBoundingBoxes b =
                com.hypixel.hytale.server.core.asset.type.blockhitbox.BlockBoundingBoxes.getAssetMap().getAsset(hb);
            return b != null && b.protrudesUnitBox();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Builds the tables from the game's asset maps; call after assets have loaded (boot). */
    public static HytaleBlocks build(BlockClasses classes, List<String> warnings) {
        BlockTypeAssetMap<String, BlockType> map = BlockType.getAssetMap();
        int n = map.getNextIndex();
        HytaleBlocks h = new HytaleBlocks(n);
        int unclassed = 0;
        List<String> unclassedKeys = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            BlockType bt = map.getAsset(i);
            if (bt == null) continue;
            String key = bt.getId();
            if (key == null) continue;
            boolean solid = bt.getMaterial() == BlockMaterial.Solid;
            String lookup = lookupKey(key, classes);
            // The game's placeholder and debug blocks are "other" on purpose; not worth a warning.
            if (classes.get(lookup) == null && !key.equals("Unknown") && !key.startsWith("Debug_")) {
                unclassed++;
                if (unclassedKeys.size() < 20) unclassedKeys.add(key);
            }
            halsmapper.core.blocks.BlockInfo info = classes.infoGameFirst(i, key, lookup, displayName(bt, key), solid);
            info.protrudes = info.blocksMovement && protrudes(bt);
            h.blocks.add(info);
        }
        IndexedLookupTableAssetMap<String, Fluid> fluids = Fluid.getAssetMap();
        for (int i = 1; i < fluids.getNextIndex(); i++) {
            Fluid f = fluids.getAsset(i);
            if (f != null && f.getId() != null) h.fluids.put(i, f.getId());
        }
        IndexedLookupTableAssetMap<String, Environment> envs = Environment.getAssetMap();
        for (int i = 1; i < envs.getNextIndex(); i++) {
            Environment e = envs.getAsset(i);
            if (e != null && e.getId() != null) h.environments.put(i, e.getId());
        }
        if (h.blocks.byKey(BlockType.EMPTY_KEY) == null) warnings.add("no block named " + BlockType.EMPTY_KEY + ": the air key is missing");
        if (unclassed > 0) warnings.add(unclassed + " block types have no class in blockclasses.json or a sidecar; counted as other: "
            + String.join(", ", unclassedKeys) + (unclassed > unclassedKeys.size() ? ", ..." : ""));
        return h;
    }
}
