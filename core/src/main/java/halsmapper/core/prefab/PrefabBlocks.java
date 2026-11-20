package halsmapper.core.prefab;

import java.util.Arrays;

/**
 * One prefab's blocks as plain arrays, the way the adapter hands them over from the game's prefab store
 * (V1.0 §3.6): offsets from the prefab's own origin, the block key, and whether the cell is a wildcard (a cell
 * that comes out differently each placement: spawner blocks, random block tables; probe P7b). Air is left out.
 */
public final class PrefabBlocks {
    public final String name;
    private int n;
    private int[] dx = new int[16];
    private int[] dy = new int[16];
    private int[] dz = new int[16];
    private String[] key = new String[16];
    private boolean[] wild = new boolean[16];

    public PrefabBlocks(String name) {
        this.name = name;
    }

    public PrefabBlocks add(int x, int y, int z, String blockKey) {
        return add(x, y, z, blockKey, false);
    }

    public PrefabBlocks add(int x, int y, int z, String blockKey, boolean wildcard) {
        if (n == dx.length) {
            int c = n * 2;
            dx = Arrays.copyOf(dx, c);
            dy = Arrays.copyOf(dy, c);
            dz = Arrays.copyOf(dz, c);
            key = Arrays.copyOf(key, c);
            wild = Arrays.copyOf(wild, c);
        }
        dx[n] = x;
        dy[n] = y;
        dz[n] = z;
        key[n] = blockKey;
        wild[n] = wildcard;
        n++;
        return this;
    }

    public int size() { return n; }
    public int dx(int i) { return dx[i]; }
    public int dy(int i) { return dy[i]; }
    public int dz(int i) { return dz[i]; }
    public String key(int i) { return key[i]; }
    public boolean wildcard(int i) { return wild[i]; }
}
