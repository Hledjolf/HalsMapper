package halsmapper.core.prefab;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;

import java.util.HashMap;
import java.util.Map;

/**
 * How common a block is in the world: lower scores are rarer. Signatures anchor on the rarest blocks so that
 * matching only tries the few places where they occur (V1.0 §3.6).
 *
 * <p>Two sources: the inventory's global histogram once it has seen enough blocks, and a static table by block
 * class until then.
 */
public interface Rarity {
    long score(String blockKey);

    /** Static: by class. Ores and containers are rare, stone and soil are everywhere. */
    static Rarity byClass(BlockTable blocks) {
        return key -> {
            BlockInfo b = blocks.byKey(key);
            BlockClass c = b == null ? BlockClass.OTHER : b.cls;
            switch (c) {
                case CONTAINER: return 10;
                case ORE: return 20;
                case LIGHT: return 30;
                case CLUTTER: return 40;
                case OTHER: return 50;
                case BUILT: return 60;
                case CROP: return 70;
                case FIRE: return 75;
                case WOOD: return 80;
                case SNOW: return 85;
                case PLANT: return 90;
                case LEAVES: return 95;
                case SAND: return 100;
                case FLUID: return 105;
                case SOIL: return 110;
                case STONE: return 120;
                case AIR: return 1000;
                default: return 50;
            }
        };
    }

    /**
     * From a histogram of block counts (key to count). Keys the histogram hasn't seen score 0: the rarest of
     * all, since the world hasn't shown one yet.
     */
    static Rarity fromHistogram(Map<String, Long> counts) {
        Map<String, Long> copy = new HashMap<>(counts);
        return key -> {
            Long c = copy.get(key);
            return c == null ? 0 : c;
        };
    }

    /**
     * The histogram when it has seen at least {@code minTotal} blocks, the static table otherwise (V1.0 §3.6:
     * "until the inventory has enough data").
     */
    static Rarity best(Map<String, Long> counts, long minTotal, BlockTable blocks) {
        long total = 0;
        for (Long c : counts.values()) total += c;
        return total >= minTotal ? fromHistogram(counts) : byClass(blocks);
    }
}
