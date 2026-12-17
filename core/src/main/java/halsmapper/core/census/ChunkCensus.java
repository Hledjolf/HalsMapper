package halsmapper.core.census;

import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.geom.Pos;
import halsmapper.core.world.Heightmap;
import halsmapper.core.world.SectionData;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What one chunk's blocks hold, for the world census (V1.1 §2.9.8): ground heights, environments, exposed terrain, ores,
 * tree trunks, plants and loose things in clusters, fluids. A pure computation over sections already read, so it runs on a
 * worker; give it a view that has the chunk's column and the four beside it ({@link #neighbours}).
 */
public final class ChunkCensus {
    /** Plants of one kind this near each other (the largest axis offset, in blocks) are one cluster. */
    public static final int CLUSTER_REACH = 2;

    private static final int[][] FACES = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}, {0, -1, 0}};

    /** Cells, and how many of them are below the ground; with {@link #cells}, for clusters. */
    private static final class Kind {
        int count;
        int under;
        final List<Pos> cells = new ArrayList<>();
    }

    private final WorldView v;
    private final BlockTable blocks;
    private final int cx;
    private final int cz;
    private final int size;

    /** Every cell of a container block, in order: the adapter reads what's in them. */
    public final List<Pos> containerCells = new ArrayList<>();
    /** The census line's block fields. */
    public final Map<String, Object> fields = new LinkedHashMap<>();

    private ChunkCensus(WorldView v, int cx, int cz) {
        this.v = v;
        this.blocks = v.blocks();
        this.cx = cx;
        this.cz = cz;
        this.size = v.sectionSize();
    }

    /** The chunks whose columns the computation touches, the chunk itself first. */
    public static int[][] neighbours(int cx, int cz) {
        return new int[][] {{cx, cz}, {cx + 1, cz}, {cx - 1, cz}, {cx, cz + 1}, {cx, cz - 1}};
    }

    public static ChunkCensus of(WorldView view, int cx, int cz) {
        ChunkCensus c = new ChunkCensus(view, cx, cz);
        c.run();
        return c;
    }

    private void run() {
        int s0 = v.source().minSection(), s1 = v.source().maxSection();
        int x0 = cx * size, z0 = cz * size;
        int[] ground = ground(s0, s1);
        int lowest = Integer.MAX_VALUE, highest = Integer.MIN_VALUE, columns = 0;
        long sum = 0;
        for (int lz = 0; lz < size; lz++) {
            for (int lx = 0; lx < size; lx++) {
                int g = ground[lz * size + lx];
                if (g == Heightmap.NONE) continue;
                lowest = Math.min(lowest, g);
                highest = Math.max(highest, g);
                sum += g;
                columns++;
            }
        }

        TreeMap<String, Integer> terrain = new TreeMap<>(), envSurface = new TreeMap<>(), envCave = new TreeMap<>();
        TreeMap<String, int[]> ores = new TreeMap<>(), fluids = new TreeMap<>();
        TreeMap<String, Kind> flora = new TreeMap<>(), things = new TreeMap<>(), trunks = new TreeMap<>();
        TreeMap<String, Integer> trees = new TreeMap<>();
        int caveCells = 0;
        for (int sy = s0; sy <= s1; sy++) {
            SectionData s = v.section(cx, sy, cz);
            if (s == null) continue;
            int oy = sy * size;
            for (int ly = 0; ly < size; ly++) {
                for (int lz = 0; lz < size; lz++) {
                    for (int lx = 0; lx < size; lx++) {
                        int i = s.index(lx, ly, lz);
                        int y = oy + ly, g = ground[lz * size + lx];
                        boolean under = g != Heightmap.NONE && y < g;
                        BlockInfo b = blocks.get(s.blocks[i]);
                        if (s.fluids[i] != 0) tally(fluids, v.source().fluids().key(s.fluids[i]), under);
                        if (b.isOpen()) {
                            String env = s.env[i] == 0 ? null : v.source().environments().key(s.env[i]);
                            if (under) {
                                caveCells++;
                                if (env != null) envCave.merge(env, 1, Integer::sum);
                            } else if (y == g + 1 && env != null) {
                                envSurface.merge(env, 1, Integer::sum);
                            }
                        }
                        if (b.isAir()) continue;
                        Pos p = null;
                        switch (b.cls) {
                            case ORE: {
                                int[] n = ores.computeIfAbsent(b.key, k -> new int[2]);
                                n[0]++;
                                if (exposed(s, lx, ly, lz)) n[1]++;
                                break;
                            }
                            case STONE:
                            case SOIL:
                            case SAND:
                            case SNOW:
                                if (exposed(s, lx, ly, lz)) terrain.merge(b.key, 1, Integer::sum);
                                break;
                            case WOOD:
                                // Logs and planks of buildings are "built"; a tree's own wood has "Trunk" in its key.
                                if (b.key.contains("_Trunk")) {
                                    kind(trunks, b.key, under);
                                    BlockInfo below = v.info(x0 + lx, y - 1, z0 + lz);
                                    if (below != null && Heightmap.isTerrain(below)) trees.merge(b.key, 1, Integer::sum);
                                }
                                break;
                            case PLANT:
                            case CROP:
                                p = new Pos(x0 + lx, y, z0 + lz);
                                kind(flora, b.key, under).cells.add(p);
                                break;
                            case CONTAINER:
                                containerCells.add(new Pos(x0 + lx, y, z0 + lz));
                                break;
                            case CLUTTER:
                            case LIGHT:
                                kind(things, b.key, under).cells.add(new Pos(x0 + lx, y, z0 + lz));
                                break;
                            default:
                                break;
                        }
                    }
                }
            }
        }

        Map<String, Object> heights = new LinkedHashMap<>();
        if (columns > 0) {
            heights.put("lowest", (long) lowest);
            heights.put("highest", (long) highest);
            heights.put("mean", Math.round((double) sum / columns));
        }
        fields.put("ground", heights);
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("surface", longs(envSurface));
        env.put("cave", longs(envCave));
        fields.put("environments", env);
        fields.put("caveCells", (long) caveCells);
        fields.put("terrain", longs(terrain));
        Map<String, Object> o = new LinkedHashMap<>();
        for (Map.Entry<String, int[]> e : ores.entrySet()) o.put(e.getKey(), pair("cells", e.getValue()[0], "exposed", e.getValue()[1]));
        fields.put("ores", o);
        Map<String, Object> t = new LinkedHashMap<>();
        for (Map.Entry<String, Kind> e : trunks.entrySet()) t.put(e.getKey(), pair("cells", e.getValue().count, "bases", trees.getOrDefault(e.getKey(), 0)));
        fields.put("trunks", t);
        fields.put("flora", clustered(flora));
        fields.put("things", clustered(things));
        Map<String, Object> f = new LinkedHashMap<>();
        for (Map.Entry<String, int[]> e : fluids.entrySet()) f.put(e.getKey(), pair("cells", e.getValue()[0], "underground", e.getValue()[1]));
        fields.put("fluids", f);
    }

    /** The highest natural ground of each column, as {@link Heightmap} has it, from the cells in the view alone. */
    private int[] ground(int s0, int s1) {
        int[] g = new int[size * size];
        java.util.Arrays.fill(g, Heightmap.NONE);
        int left = g.length;
        for (int sy = s1; sy >= s0 && left > 0; sy--) {
            SectionData s = v.section(cx, sy, cz);
            if (s == null) continue;
            for (int ly = size - 1; ly >= 0 && left > 0; ly--) {
                for (int lz = 0; lz < size; lz++) {
                    for (int lx = 0; lx < size; lx++) {
                        int i = lz * size + lx;
                        if (g[i] != Heightmap.NONE || !Heightmap.isTerrain(blocks.get(s.blocks[s.index(lx, ly, lz)]))) continue;
                        g[i] = sy * size + ly;
                        left--;
                    }
                }
            }
        }
        return g;
    }

    private static void tally(Map<String, int[]> m, String key, boolean under) {
        int[] n = m.computeIfAbsent(key, k -> new int[2]);
        n[0]++;
        if (under) n[1]++;
    }

    private static Kind kind(Map<String, Kind> m, String key, boolean under) {
        Kind k = m.get(key);
        if (k == null) m.put(key, k = new Kind());
        k.count++;
        if (under) k.under++;
        return k;
    }

    /** A face touches an open cell. Inside the section from its own cells, at its edges through the view. */
    private boolean exposed(SectionData s, int lx, int ly, int lz) {
        for (int[] d : FACES) {
            int x = lx + d[0], y = ly + d[1], z = lz + d[2];
            if (x >= 0 && y >= 0 && z >= 0 && x < size && y < size && z < size) {
                if (blocks.get(s.blocks[s.index(x, y, z)]).isOpen()) return true;
            } else if (v.isOpen(s.originX() + x, s.originY() + y, s.originZ() + z)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> clustered(Map<String, Kind> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Kind> e : m.entrySet()) {
            Kind k = e.getValue();
            Map<String, Object> f = pair("cells", k.count, "clusters", clusters(k.cells));
            f.put("underground", (long) k.under);
            out.put(e.getKey(), f);
        }
        return out;
    }

    /** How many groups the cells fall into, {@link #CLUSTER_REACH} apart or less. */
    static int clusters(List<Pos> cells) {
        Map<Pos, Boolean> left = new HashMap<>();
        for (Pos p : cells) left.put(p, true);
        int n = 0;
        int r = CLUSTER_REACH;
        for (Pos p : cells) {
            if (left.remove(p) == null) continue;
            n++;
            List<Pos> todo = new ArrayList<>();
            todo.add(p);
            while (!todo.isEmpty()) {
                Pos q = todo.remove(todo.size() - 1);
                for (int dy = -r; dy <= r; dy++)
                    for (int dz = -r; dz <= r; dz++)
                        for (int dx = -r; dx <= r; dx++) {
                            Pos near = q.offset(dx, dy, dz);
                            if (left.remove(near) != null) todo.add(near);
                        }
            }
        }
        return n;
    }

    private static Map<String, Object> pair(String a, int x, String b, int y) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(a, (long) x);
        m.put(b, (long) y);
        return m;
    }

    private static Map<String, Object> longs(Map<String, Integer> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> e : m.entrySet()) out.put(e.getKey(), (long) e.getValue());
        return out;
    }

}
