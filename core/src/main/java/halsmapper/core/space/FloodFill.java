package halsmapper.core.space;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;
import halsmapper.core.world.Heightmap;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The open-space flood fill (V1.0 §7): 6-connected open cells from a start, up to a cell count and a distance
 * (largest axis offset) from the start, never more than {@code maxAboveGround} blocks above the column's ground
 * (HM-D007: it looks for space under cover, not for sky). Breadth first, neighbours in a fixed order, so the cells
 * come out in the same order every time.
 */
public final class FloodFill {
    private static final int[][] DIRS = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}, {0, -1, 0}};

    /** Extra condition on a cell, on top of being open and within the limits. */
    public interface Filter {
        boolean accept(int x, int y, int z);
    }

    public static final class Options {
        public int maxCells = 4000;
        public int maxDistance = 24;
        public int maxAboveGround = 3;
        public Filter filter;

        public Options cells(int n) {
            maxCells = n;
            return this;
        }

        public Options distance(int d) {
            maxDistance = d;
            return this;
        }

        /**
         * Lets the fill start where a viewer stands above the ground: on a roof or a temple's top the terrain is far below
         * (roofs don't count as ground), and the 3-block limit left no space at all (hm-1-1: nothing said on a temple roof).
         */
        public Options standingAt(Heights h, Pos at) {
            int g = h.ground(at.x, at.z);
            // Only when the viewer stands above the usual limit; head room included.
            if (g != Heightmap.NONE && g != Heightmap.UNKNOWN) maxAboveGround = Math.max(maxAboveGround, at.y - g + 1);
            return this;
        }

        public Options filter(Filter f) {
            filter = f;
            return this;
        }
    }

    public static final class Result {
        public final Pos start;
        /** In fill order; empty when the start isn't open. */
        public final List<Pos> cells = new ArrayList<>();
        public final Box bounds = new Box();
        /** Stopped at the cell cap with more to fill. */
        public boolean truncated;
        /** Unknown (unloaded) cells touched: the space may go on there. */
        public int unknownTouched;
        private final Set<Long> set = new HashSet<>();

        Result(Pos start) {
            this.start = start;
        }

        public boolean contains(int x, int y, int z) {
            return set.contains(key(x, y, z));
        }

        public int size() {
            return cells.size();
        }

        void add(int x, int y, int z) {
            set.add(key(x, y, z));
            cells.add(new Pos(x, y, z));
            bounds.add(x, y, z);
        }
    }

    private FloodFill() {}

    public static long key(int x, int y, int z) {
        return (((long) x & 0x3ffffff) << 38) | (((long) y & 0xfff) << 26) | ((long) z & 0x3ffffff);
    }

    public static Result fill(Heights heights, Pos start, Options o) {
        WorldView v = heights.view();
        Result r = new Result(start);
        if (!allowed(heights, v, start.x, start.y, start.z, start, o)) return r;
        r.add(start.x, start.y, start.z);
        int head = 0;
        while (head < r.cells.size()) {
            Pos c = r.cells.get(head++);
            for (int[] d : DIRS) {
                int x = c.x + d[0], y = c.y + d[1], z = c.z + d[2];
                if (r.contains(x, y, z)) continue;
                if (!v.isKnown(x, y, z)) {
                    if (y >= v.minY() && y <= v.maxY()) r.unknownTouched++;
                    continue;
                }
                if (!allowed(heights, v, x, y, z, start, o)) continue;
                if (r.cells.size() >= o.maxCells) {
                    r.truncated = true;
                    return r;
                }
                r.add(x, y, z);
            }
        }
        return r;
    }

    private static boolean allowed(Heights h, WorldView v, int x, int y, int z, Pos start, Options o) {
        if (!v.isOpen(x, y, z)) return false;
        if (Math.abs(x - start.x) > o.maxDistance || Math.abs(y - start.y) > o.maxDistance || Math.abs(z - start.z) > o.maxDistance) {
            return false;
        }
        int g = h.ground(x, z);
        if (g != Heightmap.NONE && g != Heightmap.UNKNOWN && y - g > o.maxAboveGround) return false;
        return o.filter == null || o.filter.accept(x, y, z);
    }
}
