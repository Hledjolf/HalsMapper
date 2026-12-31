package halsmapper.hytale;

import com.hypixel.hytale.builtin.worldgen.biome.Biome;
import com.hypixel.hytale.builtin.worldgen.biome.CustomBiome;
import com.hypixel.hytale.builtin.worldgen.chunk.ChunkGenerator;
import com.hypixel.hytale.server.core.universe.world.World;
import halsmapper.core.placements.Placement;
import halsmapper.core.placements.PlacementStore;
import halsmapper.hytale.world.PlacementTrace;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Probe P18's headless half (private tooling, never run in play): {@code -Dhalsmapper.selfTest=1
 * -Dhalsmapper.p18=<radius in chunks>[,cx,cz]}. Reads a square of chunks from the generator three times (plain, noting
 * what the generator says each piece belongs to, plain again), then logs {@code P18 ...} lines: that the placements are
 * the same, the cost, our touching groups against the game's caves, the pieces per dungeon, and settlement clusters by a
 * plain rule against the custom-biome patches they stand in.
 */
final class P18Probe {
    private static final int IN_FLIGHT = 4;
    /** Caves whose entry is this far inside the square count; others may reach past its edge. */
    private static final int MARGIN = 224;

    private final World w;
    private final Consumer<String> log;

    P18Probe(World w, Consumer<String> log) {
        this.w = w;
        this.log = log;
    }

    /**
     * {@code <r>[,cx,cz]}: one square. {@code auto[,r1,r2,r3,r4]}: for each of zones 1 to 4, a square of that radius
     * (default 40, 32, 24, 24 chunks) round the point nearest the origin that the zone fills 512 blocks around.
     */
    void run(String arg) throws Exception {
        String[] a = arg.split(",");
        PlacementTrace t = PlacementTrace.of(w);
        if (t == null) {
            log.accept("P18 FAIL the world's generator isn't the older one");
            return;
        }
        log.accept("P18 seed " + w.getWorldConfig().getSeed());
        if (!a[0].trim().equals("auto")) {
            int r = Integer.parseInt(a[0].trim());
            square(t, "square", r, a.length > 2 ? Integer.parseInt(a[1].trim()) : 0, a.length > 2 ? Integer.parseInt(a[2].trim()) : 0);
        } else {
            int[] radii = {40, 32, 24, 24};
            for (int i = 1; i < a.length && i <= 4; i++) radii[i - 1] = Integer.parseInt(a[i].trim());
            for (int zone = 1; zone <= 4; zone++) {
                int[] at = find(t, "Zone" + zone + "_Tier", 512);
                if (at == null) at = find(t, "Zone" + zone + "_Tier", 1024);
                if (at == null) {
                    log.accept("P18 zone " + zone + ": no point found within 10240 blocks");
                    continue;
                }
                square(t, "zone " + zone, radii[zone - 1], at[0] >> 5, at[1] >> 5);
            }
        }
        log.accept("P18 DONE");
    }

    /** The point nearest the origin, every 512 blocks out to 10240, whose own zone and its 8 neighbours' start with {@code prefix}. */
    private int[] find(PlacementTrace t, String prefix, int step) throws Exception {
        int n = 41;
        String[] zone = new String[n * n];
        int seed = t.seed();
        CompletableFuture<Void> f = t.onGenerator(() -> {
            for (int i = 0; i < n; i++) for (int j = 0; j < n; j++) {
                var r = ((ChunkGenerator) t).getZoneBiomeResultAt(seed, (i - 20) * step, (j - 20) * step);
                zone[i * n + j] = r == null || r.getZoneResult() == null ? "" : r.getZoneResult().getZone().name();
            }
            return null;
        });
        f.get(5, TimeUnit.MINUTES);
        int[] best = null;
        long bestD = Long.MAX_VALUE;
        for (int i = 1; i < n - 1; i++) for (int j = 1; j < n - 1; j++) {
            boolean all = true;
            for (int di = -1; di <= 1 && all; di++) for (int dj = -1; dj <= 1 && all; dj++) all = zone[(i + di) * n + j + dj].startsWith(prefix);
            long d = (long) (i - 20) * (i - 20) + (long) (j - 20) * (j - 20);
            if (all && d < bestD) {
                bestD = d;
                best = new int[] {(i - 20) * step, (j - 20) * step};
            }
        }
        return best;
    }

    private void square(PlacementTrace t, String label, int r, int ox, int oz) throws Exception {
        log.accept("P18 " + label + ": square " + (2 * r + 1) + " chunks a side around block " + (ox * 32) + "," + (oz * 32));
        Map<Long, Integer> plain = new HashMap<>(), again = new HashMap<>();
        Map<Long, List<Placement>> noted = new HashMap<>();
        long tPlain = pass(t, r, ox, oz, (k, v) -> plain.put(k, sig(v).hashCode()));
        Map<String, String> facts = new ConcurrentHashMap<>();
        t.noteFacts(facts);
        long tNoted = pass(t, r, ox, oz, noted::put);
        t.noteFacts(null);
        long tAgain = pass(t, r, ox, oz, (k, v) -> again.put(k, sig(v).hashCode()));
        int chunks = plain.size();
        log.accept(String.format("P18 %s cost: %d chunks; plain %.2f ms/chunk, noting %.2f ms/chunk, plain again %.2f ms/chunk", label, chunks,
            tPlain / 1e6 / chunks, tNoted / 1e6 / chunks, tAgain / 1e6 / chunks));

        int differ = 0, pieces = 0;
        for (Map.Entry<Long, List<Placement>> e : noted.entrySet()) {
            int y = sig(e.getValue()).hashCode();
            pieces += e.getValue().size();
            if (y != plain.get(e.getKey()) || y != again.get(e.getKey())) {
                if (differ++ < 5) log.accept("P18 DIFFER chunk " + (e.getKey() >> 32) + "," + (int) (long) e.getKey());
            }
        }
        log.accept("P18 " + label + " unchanged: " + (differ == 0 ? "yes" : "NO") + ", " + differ + " of " + chunks + " chunks differ (" + pieces + " chunk-pieces)");

        PlacementStore store = new PlacementStore("p18", 5);
        for (int cx = ox - r; cx <= ox + r; cx++) for (int cz = oz - r; cz <= oz + r; cz++) store.answer(cx, cz, noted.get(PlacementStore.pack(cx, cz)));
        noted.clear();
        int minX = (ox - r) * 32, maxX = (ox + r) * 32 + 31, minZ = (oz - r) * 32, maxZ = (oz + r) * 32 + 31;
        prefix = "P18 " + label + " ";
        groups(store, facts, minX, maxX, minZ, maxZ);
        dungeons(t, store, facts, minX, maxX, minZ, maxZ);
        settlements(t, store, facts, minX, maxX, minZ, maxZ);
    }

    private String prefix = "P18 ";

    private long pass(PlacementTrace t, int r, int ox, int oz, java.util.function.BiConsumer<Long, List<Placement>> out) throws Exception {
        long t0 = System.nanoTime();
        List<long[]> todo = new ArrayList<>();
        for (int cx = ox - r; cx <= ox + r; cx++) for (int cz = oz - r; cz <= oz + r; cz++) todo.add(new long[] {cx, cz});
        for (int i = 0; i < todo.size(); i += IN_FLIGHT) {
            List<CompletableFuture<List<Placement>>> fs = new ArrayList<>();
            for (int j = i; j < Math.min(todo.size(), i + IN_FLIGHT); j++) fs.add(t.ask((int) todo.get(j)[0], (int) todo.get(j)[1]));
            for (int j = 0; j < fs.size(); j++) out.accept(PlacementStore.pack((int) todo.get(i + j)[0], (int) todo.get(i + j)[1]), fs.get(j).get(5, TimeUnit.MINUTES));
        }
        return System.nanoTime() - t0;
    }

    private static List<String> sig(List<Placement> ps) {
        List<String> s = new ArrayList<>();
        if (ps != null) for (Placement p : ps) s.add(p.key() + "|" + p.bounds + "|" + (p.parent == null ? "" : p.parent.key()));
        return s;
    }

    private static String field(String fact, String name) {
        if (fact == null) return null;
        for (String part : fact.split(";")) if (part.startsWith(name + "=")) return part.substring(name.length() + 1);
        return null;
    }

    private static boolean inner(String caveId, int minX, int maxX, int minZ, int maxZ) {
        int at = caveId.lastIndexOf('@'), comma = caveId.lastIndexOf(',');
        int x = Integer.parseInt(caveId.substring(at + 1, comma)), z = Integer.parseInt(caveId.substring(comma + 1));
        return x >= minX + MARGIN && x <= maxX - MARGIN && z >= minZ + MARGIN && z <= maxZ - MARGIN;
    }

    private static String type(String caveId) {
        return caveId.substring(0, caveId.lastIndexOf('@'));
    }

    /** Count 1: our touching groups against the generated caves, for the grouped kinds. */
    private void groups(PlacementStore store, Map<String, String> facts, int minX, int maxX, int minZ, int maxZ) {
        Map<String, Set<String>> cavesOfGroup = new LinkedHashMap<>();
        Map<String, Set<String>> groupsOfCave = new LinkedHashMap<>();
        Map<String, Integer> piecesOfGroup = new HashMap<>();
        int hiveBases = 0, hiveBasesWithCave = 0;
        for (Placement p : store.all()) {
            if (!p.groupedKind()) continue;
            List<Placement> g = store.group(p);
            String gid = g.isEmpty() ? p.key() : g.get(0).key();
            String cave = field(facts.get(p.key()), "cave");
            String c = cave == null ? "none" : cave;
            cavesOfGroup.computeIfAbsent(gid, k -> new HashSet<>()).add(c);
            piecesOfGroup.merge(gid, 1, Integer::sum);
            if (cave != null) groupsOfCave.computeIfAbsent(cave, k -> new HashSet<>()).add(gid);
            if (p.prefab.contains("Hive_Base")) {
                hiveBases++;
                if (cave != null) hiveBasesWithCave++;
            }
        }
        int same = 0, joins = 0, noCave = 0, splits = 0, innerCaves = 0;
        Map<String, Integer> joinKinds = new TreeMap<>(), splitKinds = new TreeMap<>(), sameKinds = new TreeMap<>();
        for (Map.Entry<String, Set<String>> e : groupsOfCave.entrySet()) {
            if (!inner(e.getKey(), minX, maxX, minZ, maxZ)) continue;
            innerCaves++;
            if (e.getValue().size() > 1) {
                splits++;
                List<List<Placement>> parts = new ArrayList<>();
                for (String gid : e.getValue()) {
                    List<Placement> g = store.group(store.get(gid));
                    parts.add(g.isEmpty() ? List.of(store.get(gid)) : g);
                }
                int gap = Integer.MAX_VALUE;
                for (Placement x : parts.get(0)) for (int k = 1; k < parts.size(); k++) for (Placement y : parts.get(k)) {
                    int gx = Math.max(0, Math.max(x.bounds.minX - y.bounds.maxX, y.bounds.minX - x.bounds.maxX));
                    int gy = Math.max(0, Math.max(x.bounds.minY - y.bounds.maxY, y.bounds.minY - x.bounds.maxY));
                    int gz = Math.max(0, Math.max(x.bounds.minZ - y.bounds.maxZ, y.bounds.minZ - x.bounds.maxZ));
                    gap = Math.min(gap, Math.max(gx, Math.max(gy, gz)));
                }
                List<Integer> sizes = new ArrayList<>();
                for (List<Placement> g : parts) sizes.add(g.size());
                log.accept(prefix + "split " + e.getKey() + ": groups of " + sizes + " pieces, nearest gap " + gap + " blocks");
                splitKinds.merge(type(e.getKey()) + " into " + e.getValue().size(), 1, Integer::sum);
            }
        }
        for (Map.Entry<String, Set<String>> e : cavesOfGroup.entrySet()) {
            Set<String> cs = e.getValue();
            boolean anyInner = false;
            for (String c : cs) if (!c.equals("none") && inner(c, minX, maxX, minZ, maxZ)) anyInner = true;
            if (cs.size() == 1 && cs.contains("none")) {
                noCave++;
                continue;
            }
            if (!anyInner) continue;
            if (cs.size() == 1) {
                same++;
                String c = cs.iterator().next();
                if (groupsOfCave.get(c).size() == 1) sameKinds.merge(type(c), 1, Integer::sum);
            } else {
                joins++;
                List<String> kinds = new ArrayList<>();
                for (String c : cs) kinds.add(c.equals("none") ? "no cave" : type(c));
                java.util.Collections.sort(kinds);
                joinKinds.merge(String.join(" + ", kinds), 1, Integer::sum);
            }
        }
        log.accept(prefix + "groups: " + innerCaves + " caves of the grouped kinds with their entry inside; " + same + " groups hold one cave, "
            + joins + " groups join caves, " + splits + " caves split over groups, " + noCave + " groups have no cave (anywhere in the square)");
        log.accept(prefix + "groups one-to-one by cave type: " + sameKinds);
        log.accept(prefix + "groups joined: " + joinKinds);
        log.accept(prefix + "groups split: " + splitKinds);
        log.accept(prefix + "hive bases: " + hiveBases + " pieces, " + hiveBasesWithCave + " placed by a cave");
    }

    /** Count 2: pieces per dungeon, its kind, and whether its entrance piece is there and reaches the surface. */
    private void dungeons(PlacementTrace t, PlacementStore store, Map<String, String> facts, int minX, int maxX, int minZ, int maxZ) {
        Map<String, List<Placement>> byCave = new TreeMap<>();
        for (Placement p : store.all()) {
            if (p.parent != null) continue;
            String f = facts.get(p.key());
            String cave = field(f, "cave");
            if (cave == null || !type(cave).contains("Dungeons") || !inner(cave, minX, maxX, minZ, maxZ)) continue;
            if ("scattered".equals(field(f, "node"))) continue;
            byCave.computeIfAbsent(cave, k -> new ArrayList<>()).add(p);
        }
        Map<String, List<Integer>> sizes = new TreeMap<>();
        int noEntry = 0, buried = 0;
        for (Map.Entry<String, List<Placement>> e : byCave.entrySet()) {
            Placement entry = null;
            for (Placement p : e.getValue()) if (p.prefab.contains("Entry") || p.prefab.contains("Entrance")) entry = entry == null ? p : entry;
            String kind = entry == null ? "no entry piece" : entry.prefab.substring(entry.prefab.lastIndexOf('/') + 1);
            if (entry == null) {
                noEntry++;
                List<String> names = new ArrayList<>();
                for (Placement p : e.getValue()) if (names.size() < 4) names.add(p.prefab);
                log.accept(prefix + "dungeon " + e.getKey() + " has no entry piece; first pieces " + names);
            }
            else if (entry.bounds.maxY < t.ground((entry.bounds.minX + entry.bounds.maxX) / 2, (entry.bounds.minZ + entry.bounds.maxZ) / 2)) buried++;
            sizes.computeIfAbsent(type(e.getKey()) + " / " + kind, k -> new ArrayList<>()).add(e.getValue().size());
            log.accept(prefix + "dungeon " + e.getKey() + ": " + e.getValue().size() + " pieces, entry " + (entry == null ? "none" : entry.prefab + " top " + entry.bounds.maxY
                + " ground " + t.ground((entry.bounds.minX + entry.bounds.maxX) / 2, (entry.bounds.minZ + entry.bounds.maxZ) / 2)));
        }
        for (Map.Entry<String, List<Integer>> e : sizes.entrySet()) {
            List<Integer> n = new ArrayList<>(e.getValue());
            java.util.Collections.sort(n);
            log.accept(prefix + "dungeons " + e.getKey() + ": " + n.size() + " dungeons, pieces min " + n.get(0) + " median " + n.get(n.size() / 2) + " max " + n.get(n.size() - 1));
        }
        log.accept(prefix + "dungeons: " + byCave.size() + " with their entry inside; " + noEntry + " without an entry piece, " + buried + " whose entry piece is wholly below the ground");
    }

    /**
     * Count 3: for each custom biome with surface pieces, the patches of that biome (sampled every 8 blocks, joined
     * side to side) that hold a piece, against the clusters a plain rule finds: same biome, boxes within a distance.
     */
    private void settlements(PlacementTrace t, PlacementStore store, Map<String, String> facts, int minX, int maxX, int minZ, int maxZ) {
        Map<String, List<Placement>> byBiome = new TreeMap<>();
        for (Placement p : store.all()) {
            if (p.parent != null) continue;
            String f = facts.get(p.key());
            if (f == null || field(f, "cave") != null || !f.endsWith(";custom") || !settlement(field(f, "biome"))) continue;
            byBiome.computeIfAbsent(field(f, "biome"), k -> new ArrayList<>()).add(p);
        }
        int step = 8, nx = (maxX - minX) / step + 1, nz = (maxZ - minZ) / step + 1;
        String[] grid = new String[nx * nz];
        int seed = t.seed();
        try {
            t.onGenerator(() -> {
                for (int i = 0; i < nx; i++) for (int j = 0; j < nz; j++) {
                    Biome b = ((ChunkGenerator) t).getZoneBiomeResultAt(seed, minX + i * step, minZ + j * step).getBiome();
                    grid[i * nz + j] = b instanceof CustomBiome && settlement(b.getName()) ? b.getName() : null;
                }
                return null;
            }).get(10, TimeUnit.MINUTES);
        } catch (Exception ex) {
            log.accept(prefix + "settlements: FAIL sampling biomes: " + ex);
            return;
        }
        int[] patch = new int[nx * nz];
        java.util.Arrays.fill(patch, -1);
        int patches = 0;
        Set<Integer> edgePatch = new HashSet<>();
        for (int s = 0; s < grid.length; s++) {
            if (grid[s] == null || patch[s] >= 0) continue;
            int id = patches++;
            java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
            q.add(s);
            patch[s] = id;
            while (!q.isEmpty()) {
                int c = q.poll(), i = c / nz, j = c % nz;
                if (i == 0 || j == 0 || i == nx - 1 || j == nz - 1) edgePatch.add(id);
                int[][] near = {{i + 1, j}, {i - 1, j}, {i, j + 1}, {i, j - 1}};
                for (int[] n : near) {
                    if (n[0] < 0 || n[1] < 0 || n[0] >= nx || n[1] >= nz) continue;
                    int k = n[0] * nz + n[1];
                    if (patch[k] < 0 && grid[s].equals(grid[k])) {
                        patch[k] = id;
                        q.add(k);
                    }
                }
            }
        }
        int[] dists = {16, 32, 64, 128};
        int totalPatches = 0;
        int[] totalExact = new int[dists.length];
        for (Map.Entry<String, List<Placement>> e : byBiome.entrySet()) {
            List<Placement> ps = new ArrayList<>();
            Set<Integer> held = new HashSet<>();
            Map<Placement, Integer> patchOf = new HashMap<>();
            for (Placement p : e.getValue()) {
                int i = (p.origin.x - minX) / step, j = (p.origin.z - minZ) / step;
                if (i < 0 || j < 0 || i >= nx || j >= nz) continue;
                Integer id = nearestPatch(grid, patch, nx, nz, i, j, e.getKey());
                if (id == null || edgePatch.contains(id)) continue;
                ps.add(p);
                held.add(id);
                patchOf.put(p, id);
            }
            if (ps.isEmpty()) continue;
            totalPatches += held.size();
            StringBuilder b = new StringBuilder();
            for (int d = 0; d < dists.length; d++) {
                int[] cl = clusters(ps, dists[d]);
                int n = 0;
                for (int c : cl) n = Math.max(n, c + 1);
                // A cluster is exact when it holds all of one patch's pieces and nothing else.
                Map<Integer, Set<Integer>> patchesOfCluster = new HashMap<>(), clustersOfPatch = new HashMap<>();
                for (int k = 0; k < ps.size(); k++) {
                    patchesOfCluster.computeIfAbsent(cl[k], x -> new HashSet<>()).add(patchOf.get(ps.get(k)));
                    clustersOfPatch.computeIfAbsent(patchOf.get(ps.get(k)), x -> new HashSet<>()).add(cl[k]);
                }
                int exact = 0;
                for (Map.Entry<Integer, Set<Integer>> pc : clustersOfPatch.entrySet())
                    if (pc.getValue().size() == 1 && patchesOfCluster.get(pc.getValue().iterator().next()).size() == 1) exact++;
                totalExact[d] += exact;
                b.append(", within ").append(dists[d]).append(": ").append(n).append(" clusters, ").append(exact).append(" exact");
            }
            log.accept(prefix + "settlements " + e.getKey() + ": " + ps.size() + " pieces in " + held.size() + " patches" + b);
        }
        StringBuilder b = new StringBuilder();
        for (int d = 0; d < dists.length; d++) b.append(", within ").append(dists[d]).append(" ").append(totalExact[d]).append(" exact");
        log.accept(prefix + "settlements: " + byBiome.size() + " custom biomes with pieces; " + totalPatches + " patches wholly inside" + b);
    }

    /** A settlement biome, by its name as Reference's structures table flags them. */
    private static boolean settlement(String biome) {
        if (biome == null) return false;
        for (String w : new String[] {"Village", "City", "Cities", "Town", "Camp", "Settlement"}) if (biome.contains(w)) return true;
        return false;
    }

    /** The patch at a sample, or the nearest sample of that biome within 2 steps (a piece's origin can sit just outside). */
    private static Integer nearestPatch(String[] grid, int[] patch, int nx, int nz, int i, int j, String biome) {
        for (int d = 0; d <= 2; d++) for (int a = -d; a <= d; a++) for (int c = -d; c <= d; c++) {
            int x = i + a, z = j + c;
            if (x < 0 || z < 0 || x >= nx || z >= nz) continue;
            int k = x * nz + z;
            if (biome.equals(grid[k])) return patch[k];
        }
        return null;
    }

    /** Single-linkage clusters: boxes whose gap is at most {@code d} blocks. */
    private static int[] clusters(List<Placement> ps, int d) {
        int[] parent = new int[ps.size()];
        for (int i = 0; i < parent.length; i++) parent[i] = i;
        for (int i = 0; i < ps.size(); i++) for (int j = i + 1; j < ps.size(); j++) {
            halsmapper.core.geom.Box a = ps.get(i).bounds, b = ps.get(j).bounds;
            int gx = Math.max(0, Math.max(a.minX - b.maxX, b.minX - a.maxX)), gz = Math.max(0, Math.max(a.minZ - b.maxZ, b.minZ - a.maxZ));
            if (gx <= d && gz <= d) union(parent, i, j);
        }
        Map<Integer, Integer> ids = new HashMap<>();
        int[] out = new int[ps.size()];
        for (int i = 0; i < out.length; i++) out[i] = ids.computeIfAbsent(find(parent, i), k -> ids.size());
        return out;
    }

    private static int find(int[] p, int i) {
        while (p[i] != i) i = p[i] = p[p[i]];
        return i;
    }

    private static void union(int[] p, int a, int b) {
        p[find(p, a)] = find(p, b);
    }
}
