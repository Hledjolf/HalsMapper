package halsmapper.core.describe;

import halsmapper.core.geom.Pos;
import halsmapper.core.world.WorldView;

/**
 * Whether one cell can be seen from another (V1.1 §4.3.2): a straight line between their middles, through cells that
 * don't block movement. The two cells themselves may be anything. Unknown cells block.
 */
public final class Sight {
    private Sight() {}

    /** How far a thing can be and still be described. */
    public static final int REACH = 24;

    public static boolean clear(WorldView v, Pos a, Pos b) {
        return clear(v, a, b, REACH);
    }

    /** The same, out to {@code reach} blocks. */
    public static boolean clear(WorldView v, Pos a, Pos b, int reach) {
        if (a.dist2(b) > (long) reach * reach) return false;
        int x = a.x, y = a.y, z = a.z;
        int dx = b.x - a.x, dy = b.y - a.y, dz = b.z - a.z;
        int sx = Integer.signum(dx), sy = Integer.signum(dy), sz = Integer.signum(dz);
        // Middle to middle: an axis' k-th border is crossed at (2k-1) / (2|d|) of the way. Compared in whole numbers.
        long ax = Math.abs(dx), ay = Math.abs(dy), az = Math.abs(dz);
        long nx = 1, ny = 1, nz = 1;
        for (long left = ax + ay + az; left > 0; left--) {
            boolean xBeforeY = ax > 0 && (ay == 0 || nx * ay <= ny * ax);
            boolean xBeforeZ = ax > 0 && (az == 0 || nx * az <= nz * ax);
            boolean yBeforeZ = ay > 0 && (az == 0 || ny * az <= nz * ay);
            if (xBeforeY && xBeforeZ) {
                x += sx;
                nx += 2;
            } else if (yBeforeZ) {
                y += sy;
                ny += 2;
            } else {
                z += sz;
                nz += 2;
            }
            if (x == b.x && y == b.y && z == b.z) return true;
            if (!v.isOpen(x, y, z)) return false;
        }
        return true;
    }
}
