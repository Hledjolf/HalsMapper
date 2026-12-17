package halsmapper.core.placements;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;

import java.util.List;

/**
 * A prefab the world generator put down (V1.1 §2.9.11 b): its full name, origin, turn, the box its own blocks fill, and
 * the placement whose slot or spawner block placed it. A fact of history: it stays true after players change the ground.
 * Identity is {@link #key()}; the values worked out later ({@link #columnShifts}, {@link #underground},
 * {@link #integrity}, {@link #locale}) are filled in when first needed.
 */
public final class Placement {
    /**
     * What the generator scatters by the thousand, and cave dressing (V1.1 §2.9.11 f, HM-D095): never a place, never
     * what a camp is named after, and left out of the counts for Proscenium. Patterns ({@code *} for any text) on the
     * prefab's full name. The cave rooms ({@code Cave/Nodes}, {@code Cave/Klops}, {@code Cave/Hive}) aren't scenery;
     * the boomshrooms among the nodes are.
     */
    public static final List<String> DEFAULT_SCENERY = List.of("Trees/*", "TestTree/*", "Plants/*", "Flora/*", "Orbis/Trees/*",
        "Orbis/Plants/*", "Orbis/Rocks/*", "Rock_Formations/*", "Spawn/Spawners_*", "SFX_Emitters/*", "Testing/*", "Blocksets/*",
        "Cave/Stalagmites/*", "Cave/Formations/*", "Cave/Organics/*", "Cave/Geysers/*", "*/Boomshroom/*", "*/Boomshroom_Deep/*");
    private static volatile List<String> sceneryPatterns = DEFAULT_SCENERY;
    /** Each prefab's answer, under its own lock. */
    private static final java.util.Map<String, Boolean> sceneryOf = new java.util.HashMap<>();

    /**
     * What the game lays as separate top-level pieces of one thing (V1.1 §2.9.11 f, {@code group}): touching pieces are one
     * group. Patterns on the prefab's full name, until Proscenium's {@code prefabInterest} says {@code group: true}.
     */
    public static final List<String> DEFAULT_GROUPS = List.of("Mineshaft*", "Npc/Scarak/Scarak_Hives/*");
    private static volatile List<String> groupPatterns = DEFAULT_GROUPS;

    public final String prefab;
    public final Pos origin;
    public final int yaw;
    public final Box bounds;
    /** Laid on the ground column by column; each column moved by the ground's height there less {@link #originHeight}. */
    public final boolean fitted;
    public final int originHeight;
    /** The placement being pasted when this one was; null for a top one. */
    public final Placement parent;

    /** {@code [x, z, dy]} in the prefab's own frame for each column that moved; empty when none did; null until worked out. */
    public volatile List<int[]> columnShifts;
    /** The top lies below the generator's ground; null until worked out. */
    public volatile Boolean underground;
    /** Share of its own blocks still in place (0 to 1), checked at its known position; null until measured. */
    public volatile Double integrity;
    /** Proscenium's locale, once registered. */
    public volatile String locale;
    /** Its group's id in the store (the first member's {@link #key()}), for a top piece of a grouped kind; else null. */
    public volatile String group;

    public Placement(String prefab, Pos origin, int yaw, Box bounds, boolean fitted, int originHeight, Placement parent) {
        this.prefab = prefab;
        this.origin = origin;
        this.yaw = yaw;
        this.bounds = bounds;
        this.fitted = fitted;
        this.originHeight = fitted ? originHeight : 0;
        this.parent = parent;
    }

    public String key() {
        return key(prefab, origin, yaw);
    }

    public static String key(String prefab, Pos origin, int yaw) {
        return prefab + "@" + origin.x + "," + origin.y + "," + origin.z + "@" + yaw;
    }

    /** Followed up its parents to the one that has none (the outermost placement): the whole place. */
    public Placement outermost() {
        Placement p = this;
        while (p.parent != null) p = p.parent;
        return p;
    }

    /** How many parents up to the outermost. */
    public int depth() {
        int d = 0;
        for (Placement p = parent; p != null; p = p.parent) d++;
        return d;
    }

    public static boolean scenery(String prefab) {
        synchronized (sceneryOf) {
            Boolean known = sceneryOf.get(prefab);
            if (known != null) return known;
        }
        boolean is = false;
        for (String s : sceneryPatterns) {
            if (halsmapper.core.describe.GlobMatch.fits(s, prefab)) {
                is = true;
                break;
            }
        }
        synchronized (sceneryOf) {
            sceneryOf.put(prefab, is);
        }
        return is;
    }

    /** The scenery patterns now in use. */
    public static List<String> scenery() {
        return sceneryPatterns;
    }

    /** Replaces the scenery patterns (an operator's {@code generator.json}); null or empty puts the defaults back. */
    public static void scenery(List<String> patterns) {
        sceneryPatterns = patterns == null || patterns.isEmpty() ? DEFAULT_SCENERY : List.copyOf(patterns);
        synchronized (sceneryOf) {
            sceneryOf.clear();
        }
    }

    /** A top piece of a kind laid in touching pieces (a mineshaft, a Scarak hive). */
    public boolean groupedKind() {
        if (parent != null || scenery(prefab)) return false;
        for (String g : groupPatterns) if (halsmapper.core.describe.GlobMatch.fits(g, prefab)) return true;
        return false;
    }

    public static List<String> groups() {
        return groupPatterns;
    }

    /** Replaces the group patterns (an operator's {@code generator.json}); null puts the defaults back, empty turns groups off. */
    public static void groups(List<String> patterns) {
        groupPatterns = patterns == null ? DEFAULT_GROUPS : List.copyOf(patterns);
    }

    /** Boxes that overlap or meet, with at most {@link #GAP} empty blocks between them on any axis. */
    public boolean touches(Placement o) {
        Box a = bounds, b = o.bounds;
        int g = GAP + 1;
        return a.minX <= b.maxX + g && b.minX <= a.maxX + g && a.minY <= b.maxY + g && b.minY <= a.maxY + g && a.minZ <= b.maxZ + g && b.minZ <= a.maxZ + g;
    }

    /** At most this many blocks between two touching pieces. */
    public static final int GAP = 1;

    /** From a position to the nearest point of the box, squared. */
    public long away2(int x, int y, int z) {
        long dx = beyond(x, bounds.minX, bounds.maxX), dy = beyond(y, bounds.minY, bounds.maxY), dz = beyond(z, bounds.minZ, bounds.maxZ);
        return dx * dx + dy * dy + dz * dz;
    }

    /** Whether the box holds the column, with {@code slack} blocks of give up and down. */
    public boolean holds(int x, int y, int z, int slack) {
        return x >= bounds.minX && x <= bounds.maxX && z >= bounds.minZ && z <= bounds.maxZ && y >= bounds.minY - slack && y <= bounds.maxY + slack;
    }

    public long footprint() {
        return (long) (bounds.maxX - bounds.minX + 1) * (bounds.maxZ - bounds.minZ + 1);
    }

    private static long beyond(int v, int min, int max) {
        return v < min ? (long) min - v : v > max ? (long) v - max : 0;
    }

    /**
     * The game's turn of a point in a prefab's frame, as world offsets: (1, 2) becomes (2, -1), (-1, -2) and (-2, 1) at 90,
     * 180 and 270. Turning back is the same with {@code (360 - yaw) % 360}.
     */
    public static int[] turn(int yaw, int x, int z) {
        switch (yaw) {
            case 90: return new int[] {z, -x};
            case 180: return new int[] {-x, -z};
            case 270: return new int[] {-z, x};
            default: return new int[] {x, z};
        }
    }

    @Override
    public String toString() {
        return key();
    }
}
