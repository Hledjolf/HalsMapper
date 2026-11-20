package halsmapper.core.dnc;

import halsmapper.core.geom.Box;
import halsmapper.core.world.WorldView;

/**
 * Names a cluster's shape (V1.0 §6.3). How the table's looser words are read here:
 * <ul>
 *   <li><b>Elongated</b> (tunnel): the box's longest axis L is at least 6 and at least 3 times the side
 *       of the cluster's mean cross-section (sqrt(cells / L)). The box-ratio rule as written fails for a
 *       sloping tunnel, whose box is tall; the mean cross-section doesn't.</li>
 *   <li><b>Dug, vertical axis longest:</b> a pit (there is no separate shaft).</li>
 *   <li><b>Roughly cubic</b> (dug room): the shortest box axis is at least half the longest, and 27+ cells.</li>
 *   <li><b>Clearing:</b> dug, flat (4 or fewer high), horizontal area 9+, and none of the above.
 *       <b>Excavation:</b> dug, 27+ cells, and nothing else fits.</li>
 *   <li><b>Hollow</b> (structure): every axis at least 3; at least 30% of the box's interior (the box shrunk by
 *       one on each side) is open in the current world; and the cluster encloses it: on at least 3 of the box's
 *       4 vertical faces, half or more of the face's columns hold a cluster cell. Without the last rule an
 *       L-shaped wall would count, since its box is mostly air.</li>
 *   <li><b>Floor or roof:</b> 2 or fewer thick vertically, 9+ in area. A roof when it is its columns' top for
 *       most of its cells: nothing that blocks movement above them in the current world (open sky). Anything
 *       placed above (an upper storey, a roof over a platform) makes it a floor.</li>
 *   <li><b>Pillar:</b> both horizontal axes 2 or less, 3+ high. <b>Wall:</b> one horizontal axis 2 or less,
 *       2+ high, area (length times height) 6+. Pillar is tried before wall.</li>
 *   <li>Fewer than 6 cells, or nothing fits: scatter.</li>
 * </ul>
 */
public final class ShapeClassifier {
    private ShapeClassifier() {}

    /** Sets and returns the cluster's shape. {@code live} may be null (the open-space tests then fail safe). */
    public static Shape classify(Cluster c, WorldView live) {
        c.shape = shape(c, live);
        return c.shape;
    }

    static Shape shape(Cluster c, WorldView live) {
        if (c.group == CellKind.Group.FLUID) return Shape.FLUID;
        int n = c.count();
        if (n < 6) return Shape.SCATTER;
        Box b = c.box;
        int sx = b.sizeX(), sy = b.sizeY(), sz = b.sizeZ();
        int hor = Math.max(sx, sz);
        if (c.group == CellKind.Group.DUG) {
            int len = Math.max(hor, sy);
            double side = Math.sqrt((double) n / len);
            boolean elongated = len >= 6 && len >= 3 * side;
            if (sy > hor) return Shape.PIT;
            if (elongated) return Shape.TUNNEL;
            int min = Math.min(sy, Math.min(sx, sz));
            int max = Math.max(sy, hor);
            if (n >= 27 && min * 2 >= max) return Shape.ROOM;
            if (sy <= 4 && sx * sz >= 9) return Shape.CLEARING;
            if (n >= 27) return Shape.EXCAVATION;
            return Shape.SCATTER;
        }
        if (sx >= 3 && sy >= 3 && sz >= 3 && live != null && hollow(c, live)) return Shape.STRUCTURE;
        if (sy <= 2 && sx * sz >= 9) return roofLike(c, live) ? Shape.ROOF : Shape.FLOOR;
        if (sx <= 2 && sz <= 2 && sy >= 3) return Shape.PILLAR;
        if (Math.min(sx, sz) <= 2 && sy >= 2 && hor * sy >= 6) return Shape.WALL;
        return Shape.SCATTER;
    }

    private static boolean hollow(Cluster c, WorldView live) {
        Box b = c.box;
        long interior = 0, open = 0;
        for (int y = b.minY + 1; y < b.maxY; y++) {
            for (int z = b.minZ + 1; z < b.maxZ; z++) {
                for (int x = b.minX + 1; x < b.maxX; x++) {
                    interior++;
                    if (live.isOpen(x, y, z)) open++;
                }
            }
        }
        if (interior == 0 || open * 10 < interior * 3) return false;
        int sx = b.sizeX(), sz = b.sizeZ();
        boolean[] west = new boolean[sz], east = new boolean[sz], north = new boolean[sx], south = new boolean[sx];
        for (ChangeSet.Change k : c.cells) {
            if (k.x == b.minX) west[k.z - b.minZ] = true;
            if (k.x == b.maxX) east[k.z - b.minZ] = true;
            if (k.z == b.minZ) north[k.x - b.minX] = true;
            if (k.z == b.maxZ) south[k.x - b.minX] = true;
        }
        int faces = (half(west) ? 1 : 0) + (half(east) ? 1 : 0) + (half(north) ? 1 : 0) + (half(south) ? 1 : 0);
        return faces >= 3;
    }

    private static boolean half(boolean[] cols) {
        int n = 0;
        for (boolean b : cols) {
            if (b) n++;
        }
        return n * 2 >= cols.length;
    }

    private static boolean roofLike(Cluster c, WorldView live) {
        if (live == null) return false;
        int sky = 0, counted = 0;
        int top = live.maxY();
        for (ChangeSet.Change k : c.cells) {
            if (k.y != c.box.maxY) continue;
            counted++;
            boolean open = true;
            for (int y = k.y + 1; y <= top && open; y++) {
                if (live.isFilled(k.x, y, k.z)) open = false;
            }
            if (open) sky++;
        }
        return counted > 0 && sky * 2 > counted;
    }
}
