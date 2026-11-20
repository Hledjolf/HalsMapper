package halsmapper.core.scan;

import java.util.ArrayList;
import java.util.List;

/**
 * The order sections are scanned in (design V1.0 §1.2, a decision of the mod's author): bands of one section
 * height starting at the player's, then +1, -1, +2, -2 ... skipping bands outside the world; within a band,
 * chunks in rings around the player's chunk, ring 0 first, each ring clockwise from north (north = -z).
 */
public final class ScanOrder {
    private ScanOrder() {}

    /**
     * Section ys in band order. {@code up}/{@code down} limit how many bands above and below b0 (-1 = to the
     * world's limit).
     */
    public static List<Integer> bands(int b0, int minSection, int maxSection, int up, int down) {
        List<Integer> out = new ArrayList<>();
        if (b0 >= minSection && b0 <= maxSection) out.add(b0);
        int lim = maxSection - minSection + 1;
        for (int k = 1; k <= lim; k++) {
            int a = b0 + k, b = b0 - k;
            if ((up < 0 || k <= up) && a >= minSection && a <= maxSection) out.add(a);
            if ((down < 0 || k <= down) && b >= minSection && b <= maxSection) out.add(b);
        }
        return out;
    }

    /** Rank of a band offset (section y minus b0) in band order: 0, +1 -> 1, -1 -> 2, +2 -> 3, -2 -> 4 ... */
    public static int rank(int offset) {
        if (offset == 0) return 0;
        return offset > 0 ? 2 * offset - 1 : -2 * offset;
    }

    /** Chunks {cx, cz} within {@code radius} (Chebyshev) of the centre, ring by ring, each clockwise from north. */
    public static List<int[]> rings(int cx, int cz, int radius) {
        List<int[]> out = new ArrayList<>();
        out.add(new int[] {cx, cz});
        for (int r = 1; r <= radius; r++) {
            // Start due north, walk east along the north edge, south down the east edge, west along the south
            // edge, north up the west edge, then east back to just before the start.
            for (int x = cx; x <= cx + r; x++) out.add(new int[] {x, cz - r});
            for (int z = cz - r + 1; z <= cz + r; z++) out.add(new int[] {cx + r, z});
            for (int x = cx + r - 1; x >= cx - r; x--) out.add(new int[] {x, cz + r});
            for (int z = cz + r - 1; z >= cz - r; z--) out.add(new int[] {cx - r, z});
            for (int x = cx - r + 1; x < cx; x++) out.add(new int[] {x, cz - r});
        }
        return out;
    }
}
