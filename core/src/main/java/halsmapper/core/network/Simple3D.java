package halsmapper.core.network;

/**
 * Simple-point test for topology-preserving 3D thinning, with 26-connectivity for the object and 6 for the
 * background. A point is simple when removing it changes no topology: the object cells around it form one
 * 26-component, and the background cells in its 18-neighbourhood that touch it by a face form one
 * 6-component. The 3x3x3 cube is a 27-bit mask, index {@code (dy+1)*9 + (dz+1)*3 + (dx+1)}; 13 is the centre.
 */
final class Simple3D {
    private Simple3D() {}

    static final int CENTRE = 13;
    private static final int[][] ADJ26 = new int[27][];
    private static final int[][] ADJ6 = new int[27][];
    private static final boolean[] IN18 = new boolean[27];
    private static final boolean[] FACE = new boolean[27];

    static {
        for (int i = 0; i < 27; i++) {
            int x = i % 3 - 1, z = (i / 3) % 3 - 1, y = i / 9 - 1;
            int nz = (x != 0 ? 1 : 0) + (y != 0 ? 1 : 0) + (z != 0 ? 1 : 0);
            IN18[i] = i != CENTRE && nz <= 2;
            FACE[i] = nz == 1;
            int[] a26 = new int[26];
            int[] a6 = new int[6];
            int k26 = 0, k6 = 0;
            for (int j = 0; j < 27; j++) {
                if (j == i) continue;
                int x2 = j % 3 - 1, z2 = (j / 3) % 3 - 1, y2 = j / 9 - 1;
                int ax = Math.abs(x - x2), ay = Math.abs(y - y2), az = Math.abs(z - z2);
                if (ax <= 1 && ay <= 1 && az <= 1) a26[k26++] = j;
                if (ax + ay + az == 1) a6[k6++] = j;
            }
            ADJ26[i] = java.util.Arrays.copyOf(a26, k26);
            ADJ6[i] = java.util.Arrays.copyOf(a6, k6);
        }
    }

    static int bit(int dx, int dy, int dz) {
        return (dy + 1) * 9 + (dz + 1) * 3 + (dx + 1);
    }

    /** Whether the centre of the neighbourhood {@code mask} (bit set = object) is simple. */
    static boolean isSimple(int mask) {
        // Object: 26-components among the 26 neighbours.
        int obj = mask & ~(1 << CENTRE);
        if (obj == 0) return false;
        if (components(obj, ADJ26, -1) != 1) return false;
        // Background in N18, 6-connected within N18, counting components that touch the centre by a face.
        int bg = 0;
        for (int i = 0; i < 27; i++) {
            if (IN18[i] && (mask & (1 << i)) == 0) bg |= 1 << i;
        }
        if (bg == 0) return false;
        return components(bg, ADJ6, 1) == 1;
    }

    /** Components of the set bits; with faceOnly = 1, only components containing a face neighbour count. */
    private static int components(int set, int[][] adj, int faceOnly) {
        int seen = 0, count = 0;
        int[] stack = new int[27];
        for (int s = 0; s < 27; s++) {
            if ((set & (1 << s)) == 0 || (seen & (1 << s)) != 0) continue;
            int sp = 0;
            stack[sp++] = s;
            seen |= 1 << s;
            boolean touches = FACE[s];
            while (sp > 0) {
                int c = stack[--sp];
                for (int nb : adj[c]) {
                    if ((set & (1 << nb)) != 0 && (seen & (1 << nb)) == 0) {
                        seen |= 1 << nb;
                        stack[sp++] = nb;
                        if (FACE[nb]) touches = true;
                    }
                }
            }
            if (faceOnly < 0 || touches) count++;
        }
        return count;
    }
}
