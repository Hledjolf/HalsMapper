package halsmapper.core.prefab;

import halsmapper.core.blocks.BlockTable;
import halsmapper.core.world.WorldView;

/**
 * Checks one signature at one position (V1.0 §3.6): the other two anchors first, then the full list, stopping
 * as soon as too many cells are missing for the match to reach {@code minMatch}. Wildcards are skipped.
 * Unknown cells (unloaded) count as missing.
 */
public final class Matcher {
    private Matcher() {}

    /**
     * The match percentage (0-100, rounded down) when the signature's first anchor is at (x, y, z) and the
     * match reaches {@code minMatch}; -1 otherwise. The caller has already seen the first anchor's block there.
     */
    public static int match(WorldView view, BlockTable blocks, Signature sig, int x, int y, int z, int minMatch) {
        int[] ids = sig.ids(blocks);
        int n = sig.size();
        for (int a = 1; a <= 2 && a < n; a++) {
            if (view.block(x + sig.dx[a], y + sig.dy[a], z + sig.dz[a]) != ids[a]) return -1;
        }
        int counted = sig.counted;
        long need = ((long) counted * minMatch + 99) / 100;
        long allowedMissing = counted - need;
        int missing = 0;
        for (int i = 3; i < n; i++) {
            if (sig.wild[i]) continue;
            if (view.block(x + sig.dx[i], y + sig.dy[i], z + sig.dz[i]) != ids[i]) {
                missing++;
                if (missing > allowedMissing) return -1;
            }
        }
        return (int) ((long) (counted - missing) * 100 / counted);
    }
}
