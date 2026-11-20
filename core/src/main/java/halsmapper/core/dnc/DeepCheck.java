package halsmapper.core.dnc;

import halsmapper.core.blocks.BlockTable;
import halsmapper.core.world.SectionData;
import halsmapper.core.world.WorldView;

/**
 * The baseline trust check (V1.0 §6.1 step 2), one section at a time. A natural cell (stone, soil, sand, ore)
 * is "deep" when no open cell lies within {@code reach} blocks of it on every axis (a cube, which reads "more
 * than 8 blocks from any open cell" with the cheapest metric). Players rarely change such cells without
 * leaving a trace, so if many of them differ, the generator no longer makes this chunk as it was made.
 *
 * <p>For the open test: cells below the world are filled, cells above it are open, and cells in chunks that
 * aren't loaded count as open, so a missing neighbour can only make fewer cells deep, never more.
 */
public final class DeepCheck {
    private DeepCheck() {}

    /** Running totals for one column. */
    public static final class Tally {
        public int deep;
        public int differ;

        /** True when there's enough to judge and more than {@code percent}% differ. */
        public boolean changed(int percent, int minSample) {
            return deep >= minSample && (long) differ * 100 > (long) deep * percent;
        }
    }

    /**
     * Adds one section's deep natural cells to the tally. {@code live} is the view the section was read
     * through (for its neighbours); {@code base} null means the baseline holds air here.
     */
    public static void tally(WorldView live, SectionData liveSec, SectionData base, int reach, Tally t) {
        int s = liveSec.size;
        int d = s + 2 * reach;
        boolean[] open = new boolean[d * d * d];
        int ox = liveSec.originX() - reach, oy = liveSec.originY() - reach, oz = liveSec.originZ() - reach;
        int minY = live.minY(), maxY = live.maxY();
        BlockTable table = live.blocks();
        // Fill the open grid from the section and its neighbours, a whole section at a time.
        for (int sdy = -1; sdy <= 1; sdy++) {
            for (int sdz = -1; sdz <= 1; sdz++) {
                for (int sdx = -1; sdx <= 1; sdx++) {
                    int ncx = liveSec.cx + sdx, nsy = liveSec.sy + sdy, ncz = liveSec.cz + sdz;
                    int nx0 = ncx * s, ny0 = nsy * s, nz0 = ncz * s;
                    int x0 = Math.max(nx0, ox), x1 = Math.min(nx0 + s, ox + d);
                    int y0 = Math.max(ny0, oy), y1 = Math.min(ny0 + s, oy + d);
                    int z0 = Math.max(nz0, oz), z1 = Math.min(nz0 + s, oz + d);
                    if (x0 >= x1 || y0 >= y1 || z0 >= z1) continue;
                    SectionData n = (sdx == 0 && sdy == 0 && sdz == 0) ? liveSec : null;
                    boolean outside = ny0 > maxY || ny0 + s - 1 < minY;
                    if (n == null && !outside) n = live.section(ncx, nsy, ncz);
                    for (int y = y0; y < y1; y++) {
                        for (int z = z0; z < z1; z++) {
                            for (int x = x0; x < x1; x++) {
                                boolean o;
                                if (y < minY) o = false;
                                else if (y > maxY) o = true;
                                else if (n == null) o = true;
                                else o = table.get(n.blocks[n.index(x - nx0, y - ny0, z - nz0)]).isOpen();
                                open[((y - oy) * d + (z - oz)) * d + (x - ox)] = o;
                            }
                        }
                    }
                }
            }
        }
        boolean[] near = dilate(open, d, reach);
        for (int ly = 0; ly < s; ly++) {
            for (int lz = 0; lz < s; lz++) {
                for (int lx = 0; lx < s; lx++) {
                    if (near[((ly + reach) * d + (lz + reach)) * d + (lx + reach)]) continue;
                    int i = liveSec.index(lx, ly, lz);
                    int now = liveSec.blocks[i];
                    if (!table.get(now).cls.isNaturalDeep()) continue;
                    t.deep++;
                    int was = base == null ? 0 : base.blocks[i];
                    if (was != now) t.differ++;
                }
            }
        }
    }

    /** Cube dilation by {@code r}, as three sliding-window passes (x, z, y). */
    static boolean[] dilate(boolean[] in, int d, int r) {
        boolean[] a = pass(in, d, r, 1, d, d * d);
        boolean[] b = pass(a, d, r, d, 1, d * d);
        return pass(b, d, r, d * d, 1, d);
    }

    /** One axis: {@code step} is the stride along the axis; {@code s1}, {@code s2} the strides of the other two. */
    private static boolean[] pass(boolean[] in, int d, int r, int step, int s1, int s2) {
        boolean[] out = new boolean[in.length];
        for (int a = 0; a < d; a++) {
            for (int b = 0; b < d; b++) {
                int base = a * s1 + b * s2;
                int count = 0;
                // Window [i - r, i + r]; prime with [0, r - 1].
                for (int k = 0; k < r && k < d; k++) {
                    if (in[base + k * step]) count++;
                }
                for (int i = 0; i < d; i++) {
                    int add = i + r;
                    if (add < d && in[base + add * step]) count++;
                    int drop = i - r - 1;
                    if (drop >= 0 && in[base + drop * step]) count--;
                    out[base + i * step] = count > 0;
                }
            }
        }
        return out;
    }
}
