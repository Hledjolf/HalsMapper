package halsmapper.core.survey;

import java.util.ArrayList;
import java.util.List;

/** Chunk rings around a centre: ring 0 is the centre; each ring clockwise from north (north = -z), as the scanner. */
final class Rings {
    private Rings() {}

    static List<int[]> ring(int cx, int cz, int r) {
        List<int[]> out = new ArrayList<>();
        if (r == 0) {
            out.add(new int[] {cx, cz});
            return out;
        }
        // Start at north (dx = 0, dz = -r), go clockwise: east along the north edge, down the east edge, west along
        // the south edge, up the west edge, back to just before the start.
        for (int dx = 0; dx <= r; dx++) out.add(new int[] {cx + dx, cz - r});
        for (int dz = -r + 1; dz <= r; dz++) out.add(new int[] {cx + r, cz + dz});
        for (int dx = r - 1; dx >= -r; dx--) out.add(new int[] {cx + dx, cz + r});
        for (int dz = r - 1; dz >= -r; dz--) out.add(new int[] {cx - r, cz + dz});
        for (int dx = -r + 1; dx < 0; dx++) out.add(new int[] {cx + dx, cz - r});
        return out;
    }
}
