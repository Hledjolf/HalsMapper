package halsmapper.core.space;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.geom.Pos;
import halsmapper.core.world.WorldView;

import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;

/**
 * What a filled space holds: the blocks on its boundary (each boundary cell counted once), its fluids, and its
 * contents (open blocks that aren't air, such as torches and grass). Feeds "Describe here" and the site filters
 * of {@code findSites} ({@code contains}, {@code excludes}, {@code dry}).
 */
public final class SpaceFacts {
    private static final int[][] DIRS = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}, {0, -1, 0}};

    /** Boundary blocks by key, each cell once. */
    public final TreeMap<String, Integer> exposed = new TreeMap<>();
    public final TreeMap<String, Integer> exposedClasses = new TreeMap<>();
    /** Fluid cells by fluid key. */
    public final TreeMap<String, Integer> fluids = new TreeMap<>();
    /** Open non-air blocks inside, by key. */
    public final TreeMap<String, Integer> contents = new TreeMap<>();
    public final TreeMap<String, Integer> contentClasses = new TreeMap<>();
    public int exposedTotal;
    /** Cells whose cell below blocks movement. */
    public int floored;

    public static SpaceFacts of(WorldView v, FloodFill.Result fill) {
        SpaceFacts f = new SpaceFacts();
        BlockTable t = v.blocks();
        Set<Long> seen = new HashSet<>();
        for (Pos c : fill.cells) {
            BlockInfo here = t.get(v.block(c.x, c.y, c.z));
            if (!here.isAir()) {
                bump(f.contents, here.key);
                bump(f.contentClasses, here.cls.id());
            }
            int fl = v.fluid(c.x, c.y, c.z);
            if (fl != 0) bump(f.fluids, v.source().fluids().key(fl));
            if (v.isFilled(c.x, c.y - 1, c.z)) f.floored++;
            for (int[] d : DIRS) {
                int x = c.x + d[0], y = c.y + d[1], z = c.z + d[2];
                if (!v.isFilled(x, y, z)) continue;
                if (!seen.add(FloodFill.key(x, y, z))) continue;
                BlockInfo b = t.get(v.block(x, y, z));
                bump(f.exposed, b.key);
                bump(f.exposedClasses, b.cls.id());
                f.exposedTotal++;
            }
        }
        return f;
    }

    private static void bump(TreeMap<String, Integer> m, String k) {
        Integer n = m.get(k);
        m.put(k, n == null ? 1 : n + 1);
    }

    /** Any block key, block class or fluid key present, on the boundary or inside. */
    public boolean hasBlock(String key) {
        return exposed.containsKey(key) || contents.containsKey(key);
    }

    public boolean hasClass(String cls) {
        return exposedClasses.containsKey(cls) || contentClasses.containsKey(cls);
    }

    public boolean hasFluid(String key) {
        return fluids.containsKey(key);
    }

    /** No water or lava: no fluid cells at all, and no fluid-class block on the boundary. */
    public boolean dry() {
        return fluids.isEmpty() && !hasClass(BlockClass.FLUID.id());
    }
}
