package halsmapper.core.prefab;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.geom.Box;
import halsmapper.core.work.Pace;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Slices;
import halsmapper.core.work.Stepper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Builds signatures for every enabled prefab (V1.0 §3.6) as a background job in the first minute after server
 * start. On a worker it runs at once ({@link #buildAll}); as game-thread steps (a server without worker threads)
 * it works in grains of about {@link #GRAIN_UNITS} cells, whatever the prefab's size: counting, the anchors, the
 * order and each orientation all keep their place between grains, so a prefab of tens of thousands of blocks
 * never holds the world's thread for long (a single big prefab's preparation overran a strict-mode slice by
 * 414 µs, server run 2026-11-10). The signatures are the same however the work is cut.
 *
 * <p>Each prefab gets a signature per palette and orientation: four yaw turns, and the four mirrored ones too when
 * {@link Options#mirrors} is on (only if probe P7a finds the game mirrors placements).
 *
 * <p>Anchors: the three rarest non-wildcard blocks, well spread out. The first is a cell of the rarest key
 * (so matching tries the fewest positions); the second is the cell farthest from it among the rarest keys; the
 * third the one farthest from both.
 */
public final class SignatureBuilder implements Stepper {
    /** What gets a signature. */
    public static final class Options {
        /** Prefabs with fewer counted (non-wildcard) blocks are skipped: too many false hits. */
        public int minBlocks = 12;
        /**
         * Also build mirrored orientations. On by default (V1.0 §3.6: if the game mirrors placements, real ones are
         * missed without them; probe P7a); the adapter turns it off if P7a finds the game never mirrors.
         */
        public boolean mirrors = true;
        /** Build prefabs that are mostly natural blocks (operator switch, off by default). */
        public boolean includeNatural = false;
        /** "Mostly natural": at least this percent of counted blocks are of a natural class. */
        public int naturalPercent = 75;
        /** How many rarest keys anchor 2 and 3 may come from (widened until there are 3 candidate cells). */
        public int anchorKeys = 3;
    }

    /** Work units (about one cell's handling each) per grain: about 0.15 ms in tests, well under 1 ms on a server. */
    static final int GRAIN_UNITS = 1024;
    /** A grain's worst time on a server, less what strict mode allows over: start one only with this much left. */
    static final long GRAIN_MICROS = 600;
    private final Pace pace = new Pace();

    private static final int PALETTE = 0, COUNT = 1, KEYS = 2, SORT = 3, CAND = 4, FIRST = 5, FAR = 6, FARTHER = 7,
        ORDER = 8, ORIENT = 9;

    private final PrefabCatalog catalog;
    private final Families families;
    private final Rarity rarity;
    private final BlockTable blocks;
    private final Options options;
    private final List<String> names;
    private final SignatureSet out = new SignatureSet();
    private int next;
    private int budget;

    // The prefab being built (null: none).
    private String name;
    private String family;
    private List<PrefabBlocks> palettes;
    private int pal;
    private boolean any;
    private String firstReason;
    // The palette being built.
    private int stage;
    private PrefabBlocks pb;
    private int cur;
    private int[] cells;
    private int nCells;
    private int counted, nat;
    private List<String> keys;
    private Set<String> seen;
    private int[] cand;
    private int nCand;
    private int used;
    private String scanKey;
    private int a, b, c;
    private long best;
    private int[] order;
    private int o;
    // The orientation being built.
    private int mm, rr;
    private int oc;
    private int[] dx, dy, dz;
    private String[] key;
    private boolean[] wild;
    private int ax, ay, az;
    private int cnt;
    private Box bounds;

    public SignatureBuilder(PrefabCatalog catalog, Families families, Rarity rarity, BlockTable blocks, Options options) {
        this.catalog = catalog;
        this.families = families;
        this.rarity = rarity;
        this.blocks = blocks;
        this.options = options == null ? new Options() : options;
        this.names = catalog.names();
    }

    /** The signatures so far; complete once {@link #step} has answered DONE. */
    public SignatureSet result() {
        return out;
    }

    private boolean finished() {
        return name == null && next >= names.size();
    }

    @Override
    public Status step(Slice slice) {
        pace.begin();
        while (!finished()) {
            if (!pace.room(slice, GRAIN_MICROS)) break;
            budget = GRAIN_UNITS;
            while (budget > 0 && !finished()) advance();
        }
        slice.progress(next, names.size());
        return finished() ? Status.DONE : Status.CONTINUE;
    }

    /** Builds every signature at once (on a worker, in tests, for small catalogs). */
    public static SignatureSet buildAll(PrefabCatalog catalog, Families families, Rarity rarity, BlockTable blocks, Options options) {
        SignatureBuilder b = new SignatureBuilder(catalog, families, rarity, blocks, options);
        Slices.runToEnd(b);
        return b.out;
    }

    private static boolean natural(BlockClass c) {
        switch (c) {
            case STONE: case SOIL: case SAND: case WOOD: case LEAVES: case PLANT: case CROP: case SNOW: case FLUID: case ORE:
                return true;
            default:
                return false;
        }
    }

    private boolean isAir(String key) {
        BlockInfo b = blocks.byKey(key);
        return b != null && b.cls == BlockClass.AIR;
    }

    /** Works on until the stage ends or the grain's {@link #budget} is spent; keeps its place either way. */
    private void advance() {
        if (name == null) {
            budget--;
            name = names.get(next++);
            if (!families.enabled(name)) {
                out.skip("disabled", name);
                name = null;
                return;
            }
            palettes = catalog.palettes(name);
            family = Families.familyOf(name);
            pal = 0;
            any = false;
            firstReason = "empty";
            stage = PALETTE;
            return;
        }
        switch (stage) {
            case PALETTE: {
                budget--;
                if (pal >= palettes.size()) {
                    // A prefab is reported once: built if any palette was, else skipped for its first palette's reason.
                    if (any) out.countPrefab();
                    else out.skip(firstReason, name);
                    name = null;
                    return;
                }
                pb = palettes.get(pal);
                cells = new int[Math.max(16, pb.size())];
                nCells = 0;
                counted = 0;
                nat = 0;
                cur = 0;
                stage = COUNT;
                return;
            }
            case COUNT: {
                while (cur < pb.size()) {
                    if (budget-- <= 0) return;
                    int i = cur++;
                    String k = pb.key(i);
                    if (k == null || isAir(k)) continue;
                    cells[nCells++] = i;
                    if (!pb.wildcard(i)) {
                        counted++;
                        BlockInfo bi = blocks.byKey(k);
                        if (bi != null && natural(bi.cls)) nat++;
                    }
                }
                String reason = null;
                if (counted == 0) reason = "empty";
                else if (counted < options.minBlocks) reason = "small";
                else if (!options.includeNatural && nat * 100 >= counted * options.naturalPercent) reason = "natural";
                if (reason != null) {
                    if (pal == 0) firstReason = reason;
                    endPalette();
                    return;
                }
                keys = new ArrayList<>();
                seen = new HashSet<>();
                cur = 0;
                stage = KEYS;
                return;
            }
            case KEYS: {
                // Keys of non-wildcard cells, in cell order.
                while (cur < nCells) {
                    if (budget-- <= 0) return;
                    int i = cells[cur++];
                    if (!pb.wildcard(i) && seen.add(pb.key(i))) keys.add(pb.key(i));
                }
                stage = SORT;
                return;
            }
            case SORT: {
                // Rarest first (score, then key).
                budget -= 1 + 8 * keys.size();
                keys.sort((p, q) -> {
                    int r = Long.compare(rarity.score(p), rarity.score(q));
                    return r != 0 ? r : p.compareTo(q);
                });
                seen = null;
                cand = new int[16];
                nCand = 0;
                used = 0;
                scanKey = null;
                stage = CAND;
                return;
            }
            case CAND: {
                // Candidates: cells of the rarest keys, widened until there are at least 3 cells.
                while (true) {
                    if (scanKey == null) {
                        budget--;
                        if (!(used < keys.size() && (used < options.anchorKeys || nCand < 3))) break;
                        scanKey = keys.get(used++);
                        cur = 0;
                    }
                    while (cur < nCells) {
                        if (budget-- <= 0) return;
                        int i = cells[cur++];
                        if (!pb.wildcard(i) && pb.key(i).equals(scanKey)) {
                            if (nCand == cand.length) cand = java.util.Arrays.copyOf(cand, nCand * 2);
                            cand[nCand++] = i;
                        }
                    }
                    scanKey = null;
                    if (budget <= 0) return;
                }
                a = -1;
                cur = 0;
                stage = FIRST;
                return;
            }
            case FIRST: {
                // First anchor: the first cell (original order) of the rarest key.
                String rarest = keys.get(0);
                while (cur < nCells) {
                    if (budget-- <= 0) return;
                    int i = cells[cur++];
                    if (!pb.wildcard(i) && pb.key(i).equals(rarest)) {
                        a = i;
                        break;
                    }
                }
                b = -1;
                best = -1;
                cur = 0;
                stage = FAR;
                return;
            }
            case FAR: {
                while (cur < nCand) {
                    if (budget-- <= 0) return;
                    int i = cand[cur++];
                    if (i == a) continue;
                    long d = d2(pb, a, i);
                    if (d > best) {
                        best = d;
                        b = i;
                    }
                }
                c = -1;
                best = -1;
                cur = 0;
                stage = FARTHER;
                return;
            }
            case FARTHER: {
                while (cur < nCand) {
                    if (budget-- <= 0) return;
                    int i = cand[cur++];
                    if (i == a || i == b) continue;
                    long d = Math.min(d2(pb, a, i), d2(pb, b, i));
                    if (d > best) {
                        best = d;
                        c = i;
                    }
                }
                // Order: anchors first, then the rest in their original order.
                order = new int[nCells];
                order[0] = a;
                order[1] = b;
                order[2] = c;
                o = 3;
                cur = 0;
                stage = ORDER;
                return;
            }
            case ORDER: {
                while (cur < nCells) {
                    if (budget-- <= 0) return;
                    int idx = cells[cur++];
                    if (idx != a && idx != b && idx != c) order[o++] = idx;
                }
                keys = null;
                cand = null;
                mm = 0;
                rr = 0;
                dx = null;
                stage = ORIENT;
                return;
            }
            default:
                orient();
        }
    }

    private void endPalette() {
        pal++;
        pb = null;
        cells = null;
        order = null;
        stage = PALETTE;
    }

    /** One orientation's signature, a grain's worth of cells at a time. */
    private void orient() {
        int n = order.length;
        boolean mirror = mm == 1;
        if (dx == null) {
            budget--;
            dx = new int[n];
            dy = new int[n];
            dz = new int[n];
            key = new String[n];
            wild = new boolean[n];
            ax = orientX(pb.dx(order[0]), pb.dz(order[0]), rr, mirror);
            az = orientZ(pb.dx(order[0]), pb.dz(order[0]), rr, mirror);
            ay = pb.dy(order[0]);
            oc = 0;
            cnt = 0;
            bounds = new Box();
        }
        while (oc < n) {
            if (budget-- <= 0) return;
            int k = oc++;
            int i = order[k];
            dx[k] = orientX(pb.dx(i), pb.dz(i), rr, mirror) - ax;
            dz[k] = orientZ(pb.dx(i), pb.dz(i), rr, mirror) - az;
            dy[k] = pb.dy(i) - ay;
            key[k] = pb.key(i);
            wild[k] = pb.wildcard(i);
            if (!wild[k]) cnt++;
            bounds.add(dx[k], dy[k], dz[k]);
        }
        out.add(new Signature(name, family, rr * 90, mirror, pal, dx, dy, dz, key, wild, cnt, bounds));
        dx = null;
        dy = null;
        dz = null;
        key = null;
        wild = null;
        bounds = null;
        if (++rr < 4) return;
        rr = 0;
        if (++mm < (options.mirrors ? 2 : 1)) return;
        any = true;
        endPalette();
    }

    /**
     * x after an optional mirror (x to -x) and then a clockwise yaw of {@code turns} quarter turns seen from
     * above with north = -z: one turn takes north (0,-1) to east (1,0), that is (x, z) to (-z, x).
     */
    public static int orientX(int x, int z, int turns, boolean mirror) {
        if (mirror) x = -x;
        switch (turns & 3) {
            case 0: return x;
            case 1: return -z;
            case 2: return -x;
            default: return z;
        }
    }

    public static int orientZ(int x, int z, int turns, boolean mirror) {
        if (mirror) x = -x;
        switch (turns & 3) {
            case 0: return z;
            case 1: return x;
            case 2: return -z;
            default: return -x;
        }
    }

    private static long d2(PrefabBlocks pb, int i, int j) {
        long x = pb.dx(i) - pb.dx(j), y = pb.dy(i) - pb.dy(j), z = pb.dz(i) - pb.dz(j);
        return x * x + y * y + z * z;
    }
}
