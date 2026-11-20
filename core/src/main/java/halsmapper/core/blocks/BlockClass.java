package halsmapper.core.blocks;

import java.util.Locale;

/**
 * What a block is, for finders, Detect New Construction and the analyzers (design V1.0 §2.3). FIRE is ours,
 * beyond the design's list, so the ignore list can name fire (README §7).
 */
public enum BlockClass {
    ORE, STONE, SOIL, SAND, WOOD, LEAVES, PLANT, CROP, BUILT, CLUTTER, LIGHT, CONTAINER, FLUID, SNOW, AIR, FIRE, OTHER;

    /** The lower-case name used in files and commands. */
    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** By file name; null when unknown. */
    public static BlockClass byId(String id) {
        for (BlockClass c : values()) {
            if (c.id().equals(id)) return c;
        }
        return null;
    }

    /** Natural classes Detect New Construction's baseline check compares (V1.0 §6.1 step 2). */
    public boolean isNaturalDeep() {
        return this == STONE || this == SOIL || this == SAND || this == ORE;
    }
}
