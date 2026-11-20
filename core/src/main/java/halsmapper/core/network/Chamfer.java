package halsmapper.core.network;

/**
 * 3D chamfer distance with weights 3 (face), 4 (edge) and 5 (corner), in two sweeps (V1.1 §2.1). Arrays are
 * indexed {@code (y * nz + z) * nx + x}. Seeds hold 0; every other sweepable cell starts at the cap. Cells
 * marked fixed keep their value (filled cells, and cells above the analyzed volume read as "open, at the
 * cap"). Each call sweeps one layer, so a job can stop between layers.
 */
final class Chamfer {
    private Chamfer() {}

    // Forward: processed y descending, z ascending, x ascending; these neighbours come earlier.
    static final int[][] FORWARD = build(true);
    static final int[][] BACKWARD = build(false);

    private static int[][] build(boolean forward) {
        int[][] out = new int[13][];
        int k = 0;
        int dyPrev = forward ? 1 : -1;
        int dzPrev = forward ? -1 : 1;
        int dxPrev = forward ? -1 : 1;
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                out[k++] = new int[] {dx, dyPrev, dz, weight(dx, dyPrev, dz)};
            }
        }
        for (int dx = -1; dx <= 1; dx++) out[k++] = new int[] {dx, 0, dzPrev, weight(dx, 0, dzPrev)};
        out[k] = new int[] {dxPrev, 0, 0, 3};
        return out;
    }

    static int weight(int dx, int dy, int dz) {
        int n = (dx != 0 ? 1 : 0) + (dy != 0 ? 1 : 0) + (dz != 0 ? 1 : 0);
        return n == 1 ? 3 : n == 2 ? 4 : 5;
    }

    /**
     * Sweeps one layer. Forward sweeps go from layer ny-1 down to 0, backward from 0 up; the caller calls layers
     * in that order.
     */
    static void sweepLayer(byte[] v, byte[] fixed, int nx, int ny, int nz, int y, boolean forward, int cap) {
        int[][] nb = forward ? FORWARD : BACKWARD;
        int zStart = forward ? 0 : nz - 1, zEnd = forward ? nz : -1, zStep = forward ? 1 : -1;
        int xStart = forward ? 0 : nx - 1, xEnd = forward ? nx : -1, xStep = forward ? 1 : -1;
        for (int z = zStart; z != zEnd; z += zStep) {
            for (int x = xStart; x != xEnd; x += xStep) {
                int i = (y * nz + z) * nx + x;
                if (fixed[i] != 0) continue;
                int best = v[i];
                for (int[] d : nb) {
                    int xx = x + d[0], yy = y + d[1], zz = z + d[2];
                    if (xx < 0 || yy < 0 || zz < 0 || xx >= nx || yy >= ny || zz >= nz) continue;
                    int c = v[(yy * nz + zz) * nx + xx] + d[3];
                    if (c < best) best = c;
                }
                if (best > cap) best = cap;
                v[i] = (byte) best;
            }
        }
    }

    /** Both sweeps over a whole array, for small jobs and tests. */
    static void sweepAll(byte[] v, byte[] fixed, int nx, int ny, int nz, int cap) {
        for (int y = ny - 1; y >= 0; y--) sweepLayer(v, fixed, nx, ny, nz, y, true, cap);
        for (int y = 0; y < ny; y++) sweepLayer(v, fixed, nx, ny, nz, y, false, cap);
    }
}
