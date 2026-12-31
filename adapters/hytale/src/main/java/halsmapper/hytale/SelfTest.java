package halsmapper.hytale;

import halsmapper.core.survey.AreaJob;

import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.chunk.BlockOperations;
import com.hypixel.hytale.server.core.universe.world.chunk.WorldChunk;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.spawning.assets.spawnmarker.config.SpawnMarker;
import com.hypixel.hytale.server.spawning.spawnmarkers.SpawnMarkerEntity;
import com.hypixel.hytale.component.Ref;
import halsmapper.core.dnc.BaselineFallback;
import halsmapper.core.dnc.ChangeReport;
import halsmapper.core.dnc.Cluster;
import halsmapper.core.dnc.DncJob;
import halsmapper.core.dnc.DncSettings;
import halsmapper.core.find.FinderJob;
import halsmapper.core.find.FinderKind;
import halsmapper.core.find.FinderQuery;
import halsmapper.core.geom.Pos;
import halsmapper.core.hunt.Hunt;
import halsmapper.core.hunt.HuntCreateJob;
import halsmapper.core.hunt.HuntMode;
import halsmapper.core.prefab.Signature;
import halsmapper.core.prefab.SignatureSet;
import halsmapper.core.scan.Clock;
import halsmapper.core.work.Stepper;
import halsmapper.hytale.work.WorkRunner;
import hledjolf.halsmapper.api.Capabilities;
import hledjolf.halsmapper.api.Handle;
import hledjolf.halsmapper.api.HalsMapperApi;
import hledjolf.halsmapper.api.MarkerInfo;
import hledjolf.halsmapper.api.MarkerRequest;
import hledjolf.halsmapper.api.MarkerResult;
import hledjolf.halsmapper.api.Places;
import hledjolf.halsmapper.api.PollResult;
import hledjolf.halsmapper.api.PollStatus;
import hledjolf.halsmapper.api.PrefabQuery;
import hledjolf.halsmapper.api.RouteResult;
import hledjolf.halsmapper.api.PrefabResult;
import hledjolf.halsmapper.api.SiteRef;
import hledjolf.halsmapper.api.SiteResult;
import hledjolf.halsmapper.api.Viewers;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * A headless check of the real game paths ({@code -Dhalsmapper.selfTest=1}): around the default world's origin it
 * loads chunks, then calls the places API, the finders, Detect New Construction before and after a scripted edit,
 * markers and a hunt, logging one {@code SELFTEST PASS|FAIL <check> <ms> ms: <result>} line each and a summary.
 * Test tooling only: it edits the world it runs in, so it never runs unless asked.
 */
final class SelfTest {
    static final String MOD = "Hledjolf:HalsMapperSelfTest";
    private static final int LOAD_RADIUS = 4;
    private static final long JOB_TIMEOUT_S = 240;

    private final Mapper m;
    private final Consumer<String> log;
    private int passed;
    private int total;
    private World w;
    private String world;
    private Pos centre;
    private SiteRef someSite;
    /** A chamber from the self-test's own analysis (the places cache), for describeSite and describeRoute. */
    private SiteRef networkSite;
    private final List<String> results = new ArrayList<>();
    /** Time jobs spent on the world thread, and on workers, across {@link #runJob} calls (reset per survey check). */
    private final java.util.concurrent.atomic.AtomicLong gameMicros = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong computeMicros = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong computes = new java.util.concurrent.atomic.AtomicLong();

    private final java.util.function.Function<String, HmMarkerProvider> providers;

    SelfTest(Mapper m, Consumer<String> log, java.util.function.Function<String, HmMarkerProvider> providers) {
        this.m = m;
        this.log = log;
        this.providers = providers;
    }

    void start() {
        Thread t = new Thread(this::run, "HalsMapper-selftest");
        t.setDaemon(true);
        t.start();
    }

    private interface Check {
        String run() throws Exception;
    }

    /** A check passes when it returns a result; it fails by throwing (the message is the result). */
    private void check(String name, Check c) {
        total++;
        long t0 = System.nanoTime();
        String result;
        boolean ok;
        try {
            result = c.run();
            ok = true;
        } catch (Throwable e) {
            result = e.getMessage() == null ? e.toString() : e.getMessage();
            if (!(e instanceof AssertionError)) result += " (" + e.getClass().getSimpleName() + " at " + Mapper.where(e) + ")";
            ok = false;
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        if (ok) passed++;
        String line = "SELFTEST " + (ok ? "PASS" : "FAIL") + " " + name + " " + ms + " ms: " + result;
        results.add(line);
        log.accept(line);
    }

    private static void expect(boolean cond, String why) {
        if (!cond) throw new AssertionError(why);
    }

    private <T> T onWorld(Supplier<T> s) throws Exception {
        CompletableFuture<T> f = new CompletableFuture<>();
        w.execute(() -> {
            try {
                f.complete(s.get());
            } catch (Throwable e) {
                f.completeExceptionally(e);
            }
        });
        return f.get(60, TimeUnit.SECONDS);
    }

    /**
     * V1.0 §4.3, "Threads": the game asks the provider for markers on its WorldMap thread, where the entity store
     * throws (playtest 2026-11-11: the map thread died, the map stayed blank). Refreshes the snapshot on the world
     * thread, then calls {@code update} from a plain thread with a stand-in player that has a marker, an unknown
     * player and null; none may throw or touch the store. Then checks the world's map thread is still alive.
     */
    private String markersOffThread() throws Exception {
        HmMarkerProvider prov = providers.apply(world);
        expect(prov != null, "no marker provider for " + world);
        onWorld(() -> {
            prov.refresh(w);
            return null;
        });
        com.hypixel.hytale.server.core.entity.entities.Player stand = new com.hypixel.hytale.server.core.entity.entities.Player();
        prov.seed(stand, List.of(new HmMarkerProvider.Drawn("hm:selftest", "Coordinate.png", centre.x + 0.5, centre.y, centre.z + 0.5, "Self-test",
            List.of(HmMarkerProvider.routeHere(centre, "Route here")))));
        List<Object> got = new ArrayList<>();
        Throwable[] thrown = new Throwable[1];
        com.hypixel.hytale.server.core.universe.world.worldmap.markers.MarkersCollector out =
            new com.hypixel.hytale.server.core.universe.world.worldmap.markers.MarkersCollector() {
                @Override public boolean isInViewDistance(double x, double z) { return true; }
                @SuppressWarnings("deprecation") // abstract in 0.7.6, so it must be implemented
                @Override public java.util.function.Predicate<com.hypixel.hytale.server.core.universe.PlayerRef> getPlayerMapFilter() { return r -> true; }
                @Override public void add(com.hypixel.hytale.protocol.packets.worldmap.MapMarker mk) { got.add(mk); }
                @Override public void addIgnoreViewDistance(com.hypixel.hytale.protocol.packets.worldmap.MapMarker mk) { got.add(mk); }
            };
        Thread t = new Thread(() -> {
            try {
                prov.update(w, stand, out);
                prov.update(w, new com.hypixel.hytale.server.core.entity.entities.Player(), out);
                prov.update(w, null, out);
            } catch (Throwable e) {
                thrown[0] = e;
            }
        }, "HalsMapper-selftest-map");
        t.start();
        t.join(10_000);
        prov.seed(stand, null);
        expect(thrown[0] == null, "update threw off the world thread: " + thrown[0]);
        expect(!prov.hasWarned(), "update caught an error off the world thread (see the warning above)");
        expect(got.size() == 1, "markers drawn " + got.size() + ", expected 1");
        com.hypixel.hytale.protocol.packets.worldmap.MapMarker drawnOne = got.isEmpty() ? null : (com.hypixel.hytale.protocol.packets.worldmap.MapMarker) got.get(0);
        expect(drawnOne != null && drawnOne.contextMenuItems != null && drawnOne.contextMenuItems.length == 1, "the marker lost its right-click item");
        expect(drawnOne.contextMenuItems[0].command.startsWith("hm route to "), "the menu's command must have no slash: " + drawnOne.contextMenuItems[0].command);
        boolean mapAlive = false;
        for (Thread th : Thread.getAllStackTraces().keySet()) {
            if (th.getName().startsWith("WorldMap - ") && th.isAlive()) mapAlive = true;
        }
        expect(mapAlive, "no live WorldMap thread");
        return got.size() + " marker(s) drawn from a plain thread, with a right-click item; snapshot holds " + prov.snapshotSize()
            + " player(s); WorldMap thread alive";
    }

    private void census(String arg) throws Exception {
        String[] a = arg.split(",");
        int cx = a.length > 2 ? Integer.parseInt(a[1].trim()) : 0, cz = a.length > 2 ? Integer.parseInt(a[2].trim()) : 0;
        while (m.signatures() == null) Thread.sleep(500);
        // "<r>,<cx>,<cz>,zones": no census, only which zone is where, every 512 blocks.
        if (a.length > 3 && a[3].trim().equals("zones")) {
            halsmapper.hytale.world.HytaleZones z = new halsmapper.hytale.world.HytaleZones(w);
            java.util.TreeMap<String, Integer> n = new java.util.TreeMap<>();
            for (int bz = -10240; bz <= 10240; bz += 512) {
                StringBuilder row = new StringBuilder();
                for (int bx = -10240; bx <= 10240; bx += 512) {
                    String[] c;
                    while ((c = z.zoneBiome(bx, bz)) == halsmapper.core.network.SurfaceZones.PENDING) Thread.sleep(1);
                    n.merge(String.valueOf(c[0]), 1, Integer::sum);
                    row.append(c[0] == null ? "?" : c[0].replace("Zone", "").replace("_Tier", ".").replace("Ocean", "O")).append(' ');
                }
                log.accept("CENSUS zones z " + bz + ": " + row);
            }
            log.accept("CENSUS zones " + n + " unique " + new halsmapper.hytale.world.HytaleCensus(w, false).unique());
            return;
        }
        CompletableFuture<String> end = new CompletableFuture<>();
        String no = onWorld(() -> m.census.start(w, cx, cz, Integer.parseInt(a[0].trim()), true, new Census.Listener() {
            @Override
            public void progress(int percent, int done, int total, long seconds) {
                log.accept("CENSUS " + percent + "%, " + done + " of " + total + " chunks, " + seconds + " s");
            }

            @Override
            public void finished(java.nio.file.Path folder, int done, int absent, long seconds, boolean failed) {
                end.complete((failed ? "FAILED " : "done ") + done + " chunks, " + absent + " absent, " + seconds + " s, in " + folder);
            }
        }));
        if (no != null) throw new IllegalStateException("census: " + m.lang.get(no));
        log.accept("CENSUS " + end.get(4, TimeUnit.HOURS));
    }

    /**
     * What a describe check's spot really has within 16 blocks, for triage: each ore, moss, web, root, cocoon and torch
     * block type, how many, how many the eye sees, the nearest (blocks), and how high above the feet they are.
     */
    private String around(Pos at) {
        halsmapper.core.world.WorldView v;
        synchronized (m.lock) {
            v = new halsmapper.core.world.WorldView(m.world(world).chunks);
        }
        Pos eye = at.offset(0, 1, 0);
        halsmapper.core.space.Heights hs = new halsmapper.core.space.Heights(v);
        boolean sky = hs.outside(at.x, at.y, at.z);
        halsmapper.core.space.FloodFill.Options fo = new halsmapper.core.space.FloodFill.Options();
        if (!sky) fo.filter((x, y, z) -> !hs.outside(x, y, z));
        halsmapper.core.space.FloodFill.Result fill = halsmapper.core.space.FloodFill.fill(hs, at, fo);
        StringBuilder head = new StringBuilder("sky " + sky + ", fill " + fill.size() + (fill.truncated ? " (cut)" : "") + " " + fill.bounds.min() + ".." + fill.bounds.max()
            + ", ground here " + hs.ground(at.x, at.z) + "; in or by the fill:");
        java.util.TreeMap<String, Integer> reached = new java.util.TreeMap<>();
        for (Pos c : fill.cells) {
            for (int[] d : new int[][] {{0, 0, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}}) {
                halsmapper.core.blocks.BlockInfo b = v.info(c.x + d[0], c.y + d[1], c.z + d[2]);
                if (b == null || b.isAir()) continue;
                if (b.key.startsWith("Ore_") || b.key.contains("Moss_Cave") || b.key.contains("SpiderWeb") || b.key.contains("Torch")) reached.merge(b.key, 1, Integer::sum);
            }
        }
        head.append(' ').append(reached).append(" | ");
        halsmapper.core.describe.Scene sc = new halsmapper.core.describe.Scene(hs, at, m.lang, m.describer());
        while (!sc.step()) { }
        head.append("scene: ").append(sc.trace()).append(" | ");
        java.util.TreeMap<String, int[]> t = new java.util.TreeMap<>();
        int r = 16;
        for (int y = at.y - r; y <= at.y + r; y++) for (int z = at.z - r; z <= at.z + r; z++) for (int x = at.x - r; x <= at.x + r; x++) {
            halsmapper.core.blocks.BlockInfo b = v.info(x, y, z);
            if (b == null || b.isAir()) continue;
            String k = b.key;
            if (!(k.startsWith("Ore_") || k.contains("Moss_Cave") || k.contains("SpiderWeb") || k.contains("Roots") || k.contains("Cocoon") || k.contains("Torch"))) continue;
            Pos p = new Pos(x, y, z);
            int[] s = t.computeIfAbsent(k, q -> new int[] {0, 0, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE});
            s[0]++;
            if (halsmapper.core.describe.Sight.clear(v, eye, p)) {
                s[1]++;
                s[2] = Math.min(s[2], (int) Math.round(Math.sqrt(p.dist2(eye))));
            }
            s[3] = Math.min(s[3], y - at.y);
            s[4] = Math.max(s[4], y - at.y);
        }
        StringBuilder out = new StringBuilder(head);
        for (Map.Entry<String, int[]> e : t.entrySet()) {
            int[] s = e.getValue();
            out.append(out.length() == head.length() ? "" : "; ").append(e.getKey()).append(' ').append(s[0]).append(" seen ").append(s[1])
                .append(s[1] > 0 ? " nearest " + s[2] : "").append(" dy ").append(s[3]).append("..").append(s[4]);
        }
        return out.toString();
    }

    /**
     * Test runs only ({@code -Dhalsmapper.describeCheck=<x>,<z>,<radius>}): what {@code /hm describe} says in the chambers
     * and tunnels nearest a point, asked as the command asks it, with a position and no site id (HM-D070). Lines start
     * "DESCRIBECHECK"; what each sentence was made from is in the "places:" log line before it.
     */
    private void describeCheck(String arg) throws Exception {
        Places p = HalsMapperApi.places(MOD).orElse(null);
        if (p == null) {
            log.accept("DESCRIBECHECK no places API");
            return;
        }
        if (arg.indexOf(';') >= 0) {
            // Positions, "x,y,z;x,y,z;": what it says at each, and how long it took the first time and the second.
            while (m.signatures() == null) Thread.sleep(500);
            for (String one : arg.split(";")) {
                if (one.isBlank()) continue;
                Pos at = walkEnd(one);
                // The generator's own record of the prefabs here, asked first (V1.1 §2.9.11 e); else block matching answers.
                try {
                    List<halsmapper.core.placements.Placement> asked = m.generator.near(world, at, 48).get(180, TimeUnit.SECONDS);
                    log.accept("DESCRIBECHECK   generator: " + (asked == null ? "can't be asked here" : asked.size() + " placements within 48; " + String.join(" | ", m.generator.status())));
                } catch (java.util.concurrent.TimeoutException e) {
                    log.accept("DESCRIBECHECK   generator: no answer in 180 s: " + String.join(" | ", m.generator.status()));
                }
                for (int round = 1; round <= 2; round++) {
                    long t0 = System.nanoTime();
                    PollResult res = await(p, p.describeSite(SiteRef.at(apiPos(at)), "detailed", null));
                    log.accept("DESCRIBECHECK " + at + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms: "
                        + (res.status() == PollStatus.OK ? res.siteText().text().text() : res.status() + " " + res.reason()));
                }
                log.accept("DESCRIBECHECK   prefabs: " + onWorld(() -> {
                    synchronized (m.lock) {
                        TreeSet<String> l = new TreeSet<>();
                        for (int cx = Math.floorDiv(at.x - 32, 32); cx <= Math.floorDiv(at.x + 32, 32); cx++) {
                            for (int cz = Math.floorDiv(at.z - 32, 32); cz <= Math.floorDiv(at.z + 32, 32); cz++) {
                                List<halsmapper.core.prefab.PrefabHit> hs = m.world(world).prefabHits(cx, cz);
                                if (hs == null) continue;
                                for (halsmapper.core.prefab.PrefabHit h : hs) {
                                    if (m.families.enabled(h.prefab)) l.add(h.prefab + " " + h.match + "% " + h.bounds.min() + ".." + h.bounds.max());
                                }
                            }
                        }
                        return l.size() > 12 ? new ArrayList<>(l).subList(0, 12) + " and " + (l.size() - 12) + " more" : l.toString();
                    }
                }));
                log.accept("DESCRIBECHECK   around: " + onWorld(() -> around(at)));
            }
            return;
        }
        String[] a = arg.split(",");
        int x = Integer.parseInt(a[0].trim()), z = Integer.parseInt(a[1].trim()), r = Integer.parseInt(a[2].trim());
        AreaJob job;
        synchronized (m.lock) {
            job = AreaJob.around(m.surveys.forWorld(world), x, z, r, m.surveys.noWorkers());
        }
        runJob("describe check", job);
        Map<Pos, String> spots = new LinkedHashMap<>();
        synchronized (m.lock) {
            halsmapper.core.network.Network net = job.network();
            List<halsmapper.core.network.Node> nodes = new ArrayList<>();
            for (halsmapper.core.network.Node n : net.nodes()) {
                if (n.floor != null && n.depth > 0 && n.type != halsmapper.core.network.NodeType.SURFACE) nodes.add(n);
            }
            nodes.sort((n, o) -> Long.compare(flat2(n.pos, x, z), flat2(o.pos, x, z)));
            for (halsmapper.core.network.Node n : nodes.subList(0, Math.min(14, nodes.size()))) spots.put(n.floor, n.id);
            int tunnels = 0;
            for (halsmapper.core.network.Node n : nodes) {
                for (halsmapper.core.network.Edge e : net.edgesAt(n.id)) {
                    if (tunnels >= 4 || e.polyline.size() < 5 || e.kind != halsmapper.core.network.EdgeKind.TUNNEL) continue;
                    if (spots.put(e.polyline.get(e.polyline.size() / 2), e.id) == null) tunnels++;
                }
            }
        }
        ChunkStore cs = Universe.get().getWorld(world).getChunkStore();
        java.util.TreeSet<String> different = new java.util.TreeSet<>();
        int asked = 0;
        for (Map.Entry<Pos, String> s : spots.entrySet()) {
            Pos at = s.getKey();
            List<CompletableFuture<Ref<ChunkStore>>> loads = new ArrayList<>();
            int cx = Math.floorDiv(at.x, 32), cz = Math.floorDiv(at.z, 32);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    final int fx = cx + dx, fz = cz + dz;
                    loads.add(onWorld(() -> cs.getChunkReferenceAsync(ChunkUtil.indexChunk(fx, fz)))); loads.addAll(onWorld(() -> sections(cs, fx, fz)));
                }
            }
            for (CompletableFuture<Ref<ChunkStore>> f : loads) f.get(120, TimeUnit.SECONDS);
            PollResult res = await(p, p.describeSite(SiteRef.at(apiPos(at)), "detailed", null));
            String words = res.status() == PollStatus.OK ? res.siteText().text().text() : res.status() + " " + res.reason();
            log.accept("DESCRIBECHECK " + at.x + "," + at.y + "," + at.z + " (" + s.getValue() + "): " + words);
            different.add(words);
            asked++;
        }
        log.accept("DESCRIBECHECK done: " + asked + " places, " + different.size() + " different sentences");
    }

    private static long flat2(Pos p, int x, int z) {
        long dx = p.x - x, dz = p.z - z;
        return dx * dx + dz * dz;
    }

    /**
     * Test runs only ({@code -Dhalsmapper.dumpNodes=<id>;<id>}): stitches the survey around each node as a hunt does
     * and logs the node, its exits, the nodes at their far ends and every node within 24 blocks (HM-D025: why was a
     * site a dead end). Lines start "NODEDUMP"; also written to the world's folder as node-dump.txt.
     */
    private void dumpNodes(String ids) throws Exception {
        StringBuilder all = new StringBuilder();
        java.util.function.Consumer<String> out = line -> {
            log.accept("NODEDUMP " + line);
            all.append(line).append(System.lineSeparator());
        };
        for (String id : ids.split(";")) {
            id = id.trim();
            if (id.isEmpty()) continue;
            String[] parts = id.split(":");
            String[] xyz = parts[parts.length - 1].split(",");
            int x = Integer.parseInt(xyz[0]), z = Integer.parseInt(xyz[2]);
            AreaJob job;
            synchronized (m.lock) {
                job = AreaJob.around(m.surveys.forWorld(world), x, z, 48, m.surveys.noWorkers());
            }
            Stepper.Status st = runJob("dump " + id, job);
            out.accept("== " + id + " (area job " + st + ", " + job.coldChunks() + " cold chunks)");
            halsmapper.core.network.Network net;
            synchronized (m.lock) {
                net = job.network();
            }
            halsmapper.core.network.Node n = net == null ? null : net.node(id);
            if (n == null) {
                out.accept("  not in the stitched network; nodes within 24 blocks of " + x + "," + z + ":");
                Pos at = new Pos(x, Integer.parseInt(xyz[1]), z);
                if (net != null) for (halsmapper.core.network.Node o : net.nodes()) {
                    if (o.pos.distance(at) <= 24) out.accept("    " + nodeLine(o, at));
                }
                continue;
            }
            out.accept("  node " + nodeLine(n, n.pos));
            out.accept("  floor " + n.floor + " floorArea " + n.floorArea + " ceiling " + n.ceilingMin + ".." + n.ceilingMax
                + " axes " + java.util.Arrays.toString(n.axes) + " bounds " + n.bounds.minX + "," + n.bounds.minY + "," + n.bounds.minZ
                + " .. " + n.bounds.maxX + "," + n.bounds.maxY + "," + n.bounds.maxZ + " depth " + n.depth + " provisional " + n.provisional
                + " env " + n.environment);
            out.accept("  exposed " + top(n.exposed, 6) + " fluids " + n.fluids);
            for (halsmapper.core.network.Edge e : net.edgesAt(n.id)) {
                String other = e.from.equals(n.id) ? e.to : e.from;
                halsmapper.core.network.Node o = net.node(other);
                out.accept("  exit " + e.id + ": " + e.kind + " length " + e.length + " climb " + e.climb + " drop " + e.drop
                    + " steepest " + e.steepestStep + " falls fwd " + e.dropBy + " at " + e.dropAt + " back " + e.backDropBy + " at " + e.backDropAt
                    + (e.wet ? " wet" : "") + (e.ravine ? " ravine" : "") + (e.provisional ? " provisional" : "") + " portal " + e.portal
                    + " polyline " + e.polyline.size() + " pts " + (e.polyline.isEmpty() ? "" : e.polyline.get(0) + " .. "
                    + e.polyline.get(e.polyline.size() - 1)) + " boundary " + top(e.boundary, 4));
                out.accept("    to " + (o == null ? other + " (missing)" : nodeLine(o, n.pos)));
            }
            out.accept("  within 24 blocks:");
            for (halsmapper.core.network.Node o : net.nodes()) {
                if (o != n && o.pos.distance(n.pos) <= 24) {
                    out.accept("    " + nodeLine(o, n.pos) + " exits " + o.exits.size());
                }
            }
        }
        m.files.writeText(world, "node-dump.txt", all.toString());
        log.accept("NODEDUMP done");
    }

    /**
     * Test runs only ({@code -Dhalsmapper.huntCheck=<x>,<y>,<z>}): an Easy hunt from a point, through the engine's own
     * start, then what a playtester would meet: checkpoint spacing along the trail, the trail's largest gap, and where
     * the chest went against the site's bounds (playtest 2026-11-15). Lines start "HUNTCHECK".
     */
    private void huntCheck(String arg) throws Exception {
        String[] a = arg.split(",");
        Pos start = new Pos(Integer.parseInt(a[0].trim()), Integer.parseInt(a[1].trim()), Integer.parseInt(a[2].trim()));
        // The chest placer reads the live world, as it does around a player: load and pin the hunt's area first
        // (headless, with nobody there, those chunks aren't loaded and every cell reads as unknown).
        ChunkStore cs = w.getChunkStore();
        int ccx = Math.floorDiv(start.x, 32), ccz = Math.floorDiv(start.z, 32);
        List<CompletableFuture<Ref<ChunkStore>>> loads = new ArrayList<>();
        for (int cx = ccx - 4; cx <= ccx + 4; cx++) {
            for (int cz = ccz - 4; cz <= ccz + 4; cz++) {
                final int fx = cx, fz = cz;
                loads.add(onWorld(() -> cs.getChunkReferenceAsync(ChunkUtil.indexChunk(fx, fz)))); loads.addAll(onWorld(() -> sections(cs, fx, fz)));
            }
        }
        for (CompletableFuture<Ref<ChunkStore>> f : loads) pinned.add(f.get(120, TimeUnit.SECONDS));
        int kept = onWorld(() -> keepLoaded(cs, true));
        log.accept("HUNTCHECK loaded " + loads.size() + " chunks around the start (" + kept + " pinned)");
        Hunts.Spec sp = new Hunts.Spec();
        sp.hunter = UUID.nameUUIDFromBytes("huntcheck".getBytes());
        sp.start = start;
        sp.mode = HuntMode.EASY;
        CompletableFuture<Hunts.Outcome> f = new CompletableFuture<>();
        String refused = onWorld(() -> m.hunts.start(w, sp, f::complete));
        if (refused != null) {
            log.accept("HUNTCHECK refused " + refused);
            return;
        }
        Hunts.Outcome o = f.get(600, TimeUnit.SECONDS);
        if (!o.ok()) {
            log.accept("HUNTCHECK failed " + o.failure);
            return;
        }
        Hunt h = o.hunt;
        log.accept("HUNTCHECK site " + h.siteId + " at " + h.sitePos + ", " + h.sitePos.distance(start) + " blocks out; "
            + h.checkpoints.size() + " checkpoints; trail " + h.trail.size() + " lights");
        // Checkpoints as distances along the trail.
        int maxLight = 0;
        for (int i = 1; i < h.trail.size(); i++) maxLight = Math.max(maxLight, h.trail.get(i).pos.distance(h.trail.get(i - 1).pos));
        StringBuilder cps = new StringBuilder();
        Pos prev = h.entrancePos;
        int maxCp = 0;
        for (Hunt.Checkpoint c : h.checkpoints) {
            int along = alongTrail(h, prev, c.pos);
            maxCp = Math.max(maxCp, along);
            cps.append(c.nodeId.substring(c.nodeId.indexOf(':', c.nodeId.indexOf(':', c.nodeId.indexOf(':') + 1) + 1) + 1)).append(" (+").append(along).append(") ");
            prev = c.pos;
        }
        halsmapper.core.hunt.BlockChange chest = h.change("chest");
        int last = alongTrail(h, prev, chest.pos);
        log.accept("HUNTCHECK checkpoints, paces along the trail since the last: " + cps + "| to the chest +" + last);
        log.accept("HUNTCHECK largest checkpoint gap " + Math.max(maxCp, last) + " paces; largest gap between lights " + maxLight + " blocks");
        log.accept("HUNTCHECK chest at " + chest.pos + "; site standing spot " + h.sitePos + " (dy " + (chest.pos.y - h.sitePos.y) + ")");
        log.accept("HUNTCHECK note: " + String.join(" | ", h.note.steps));
        // What a walker meets at each light (playtest 2026-11-16: stalactites to break, an unannounced drop): the
        // floor under it, anything in the two cells a player walks through, and big floor steps between lights.
        StringBuilder walk = new StringBuilder();
        Integer lastFloor = null;
        int blocked = 0, drops = 0;
        for (int i = 0; i < h.trail.size(); i++) {
            Pos t = h.trail.get(i).pos;
            String[] info = onWorld(() -> {
                halsmapper.core.world.WorldView v;
                synchronized (m.lock) {
                    v = new halsmapper.core.world.WorldView(m.world(world).chunks);
                }
                int fy = Integer.MIN_VALUE;
                for (int d = 0; d <= 10; d++) {
                    halsmapper.core.blocks.BlockInfo b = v.info(t.x, t.y - d, t.z);
                    if (b != null && b.blocksMovement) {
                        fy = t.y - d;
                        break;
                    }
                }
                StringBuilder in = new StringBuilder();
                if (fy != Integer.MIN_VALUE) {
                    for (int dy = 1; dy <= 3; dy++) {
                        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                            halsmapper.core.blocks.BlockInfo b = v.info(t.x + dx, fy + dy, t.z + dz);
                            if (b == null || b.isAir()) continue;
                            String k = b.key;
                            if (k.contains("Stalact") || k.contains("Stalag") || (dx == 0 && dz == 0 && dy <= 2 && b.blocksMovement)) {
                                in.append(k).append('@').append(dx).append(',').append(dy).append(',').append(dz).append(' ');
                            }
                        }
                    }
                }
                return new String[] {fy == Integer.MIN_VALUE ? "none" : String.valueOf(fy), in.toString().trim()};
            });
            Integer fy = info[0].equals("none") ? null : Integer.parseInt(info[0]);
            boolean drop = lastFloor != null && fy != null && lastFloor - fy >= 3;
            if (drop) drops++;
            if (!info[1].isEmpty()) blocked++;
            if (drop || !info[1].isEmpty() || fy == null) {
                walk.append(System.lineSeparator()).append("   light ").append(i).append(" ").append(t).append(" (route node ").append(h.trail.get(i).routeIndex)
                    .append("): floor ").append(info[0]).append(drop ? ", DROP of " + (lastFloor - fy) : "")
                    .append(info[1].isEmpty() ? "" : ", in the way: " + info[1]);
            }
            if (fy != null) lastFloor = fy;
        }
        log.accept("HUNTCHECK walking the trail: " + blocked + " lights with something in the way, " + drops + " drops of 3 or more" + walk);
        onWorld(() -> m.hunts.cancel(w, h.id));
        log.accept("HUNTCHECK done");
    }

    /** Distance walked along the trail between the lights nearest two points (straight-line when no trail). */
    private static int alongTrail(Hunt h, Pos a, Pos b) {
        if (h.trail.isEmpty()) return a.distance(b);
        int ia = nearestLight(h, a), ib = nearestLight(h, b);
        int d = 0;
        for (int i = Math.min(ia, ib) + 1; i <= Math.max(ia, ib); i++) d += h.trail.get(i).pos.distance(h.trail.get(i - 1).pos);
        return d;
    }

    private static int nearestLight(Hunt h, Pos p) {
        int best = 0;
        long bd = Long.MAX_VALUE;
        for (int i = 0; i < h.trail.size(); i++) {
            long d = h.trail.get(i).pos.dist2(p);
            if (d < bd) {
                bd = d;
                best = i;
            }
        }
        return best;
    }

    /**
     * Test runs only ({@code -Dhalsmapper.huntTiming=<x>,<y>,<z>}): how long a hunt takes through the engine's own
     * start (HM-D026's estimate for Medium beyond the 96-block cap). Medium at radius 96, then 192, each twice (new
     * ground, then the same ground surveyed); each hunt is cleared after. Lines start "HUNTTIMING".
     */
    private void huntTiming(String arg) throws Exception {
        String[] a = arg.split(",");
        Pos start = new Pos(Integer.parseInt(a[0].trim()), Integer.parseInt(a[1].trim()), Integer.parseInt(a[2].trim()));
        int k = 0;
        for (int radius : new int[] {96, 192}) {
            for (String pass : new String[] {"first", "again"}) {
                Hunts.Spec sp = new Hunts.Spec();
                sp.hunter = UUID.nameUUIDFromBytes(("timing" + k).getBytes());
                sp.start = start;
                sp.mode = HuntMode.MEDIUM;
                sp.radius = radius;
                sp.owner = "timing:" + (k++);
                CompletableFuture<Hunts.Outcome> f = new CompletableFuture<>();
                long t0 = System.nanoTime();
                String refused = onWorld(() -> m.hunts.start(w, sp, f::complete));
                if (refused != null) {
                    log.accept("HUNTTIMING radius " + radius + " " + pass + ": refused " + refused);
                    continue;
                }
                Hunts.Outcome o = f.get(600, TimeUnit.SECONDS);
                long ms = (System.nanoTime() - t0) / 1_000_000;
                Runtime rt = Runtime.getRuntime();
                long heapMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
                if (!o.ok()) {
                    log.accept("HUNTTIMING radius " + radius + " " + pass + ": " + ms + " ms, failed " + o.failure + ", heap " + heapMb + " MB");
                    continue;
                }
                Hunt h = o.hunt;
                log.accept("HUNTTIMING radius " + radius + " " + pass + ": " + ms + " ms; site " + h.siteId + " " + h.sitePos.distance(start)
                    + " blocks out, " + h.checkpoints.size() + " checkpoints, " + h.note.steps.size() + " note steps"
                    + (h.notice == null ? "" : ", notice: " + h.notice) + "; heap " + heapMb + " MB");
                onWorld(() -> m.hunts.clearFor(w, sp.owner));
            }
        }
        log.accept("HUNTTIMING done");
    }

    /**
     * Test runs only ({@code -Dhalsmapper.caveReport=<x>,<z>,<radius>}): V1.1 §10's "Real caves" report over the
     * survey around a point. Lines start "CAVEREPORT"; also written as cave-report.txt.
     */
    private void caveReport(String arg) throws Exception {
        String[] a = arg.split(",");
        int x = Integer.parseInt(a[0].trim()), z = Integer.parseInt(a[1].trim()), r = Integer.parseInt(a[2].trim());
        AreaJob job;
        synchronized (m.lock) {
            job = AreaJob.around(m.surveys.forWorld(world), x, z, r, m.surveys.noWorkers());
        }
        long t0 = System.nanoTime();
        Stepper.Status st = runJob("cave report", job);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        halsmapper.core.network.Network net;
        synchronized (m.lock) {
            net = job.network();
        }
        StringBuilder all = new StringBuilder();
        java.util.function.Consumer<String> out = line -> {
            log.accept("CAVEREPORT " + line);
            all.append(line).append(System.lineSeparator());
        };
        out.accept("area " + x + "," + z + " radius " + r + ": job " + st + " in " + ms + " ms, " + job.coldChunks() + " cold chunks; "
            + net.nodeCount() + " nodes, " + net.edgeCount() + " edges");
        java.util.TreeMap<String, Integer> nodes = new java.util.TreeMap<>(), edges = new java.util.TreeMap<>();
        List<Integer> spans = new ArrayList<>();
        int halls = 0, lonely = 0, huge = 0, provisional = 0, openBeside = 0, openStacked = 0;
        List<String> lonelyIds = new ArrayList<>(), hugeIds = new ArrayList<>();
        for (halsmapper.core.network.Node n : net.nodes()) {
            nodes.merge(n.type.name(), 1, Integer::sum);
            if (n.provisional) provisional++;
            if (n.type != halsmapper.core.network.NodeType.CHAMBER) continue;
            if (n.hall) halls++;
            int span = Math.max(n.bounds.maxX - n.bounds.minX, Math.max(n.bounds.maxY - n.bounds.minY, n.bounds.maxZ - n.bounds.minZ)) + 1;
            spans.add(span);
            if (span > 64) {
                huge++;
                if (hugeIds.size() < 8) hugeIds.add(n.id + " span " + span);
            }
            if (net.edgesAt(n.id).isEmpty()) {
                lonely++;
                if (lonelyIds.size() < 8) lonelyIds.add(n.id + " r " + n.radius);
            }
        }
        for (halsmapper.core.network.Edge e : net.edges()) {
            edges.merge(e.kind.name(), 1, Integer::sum);
            if (e.kind == halsmapper.core.network.EdgeKind.OPENING) openBeside++;
            if (e.kind == halsmapper.core.network.EdgeKind.DROP && e.length == 0 && e.portal != null) openStacked++;
        }
        java.util.Collections.sort(spans);
        out.accept("nodes by kind " + nodes + "; provisional " + provisional);
        out.accept("edges by kind " + edges);
        out.accept("chambers " + spans.size() + " (" + halls + " long); span in blocks: median "
            + (spans.isEmpty() ? 0 : spans.get(spans.size() / 2)) + ", 90th "
            + (spans.isEmpty() ? 0 : spans.get(spans.size() * 9 / 10)) + ", largest " + (spans.isEmpty() ? 0 : spans.get(spans.size() - 1)));
        out.accept("openings: beside " + openBeside + ", stacked (new drop edges) " + openStacked);
        out.accept("chambers spanning over 64 blocks (oversize stand-in): " + huge + " " + hugeIds);
        out.accept("chambers with no edges: " + lonely + " " + lonelyIds);
        m.files.writeText(world, "cave-report.txt", all.toString());
        log.accept("CAVEREPORT done");
    }

    private static String nodeLine(halsmapper.core.network.Node o, Pos from) {
        return o.id + " " + o.type + " at " + o.pos + " (" + Math.round(o.pos.distance(from)) + " away, dy " + (o.pos.y - from.y)
            + ") r " + o.radius + (o.hall ? " hall" : "") + " floorArea " + o.floorArea;
    }

    private static String top(java.util.Map<String, Integer> m, int k) {
        List<java.util.Map.Entry<String, Integer>> es = new ArrayList<>(m.entrySet());
        es.sort((a, b) -> b.getValue() - a.getValue());
        return es.subList(0, Math.min(k, es.size())).toString();
    }

    /** Collections so far, by every collector (any thread's pause stops the world thread too). */
    private static long collections() {
        long n = 0;
        for (java.lang.management.GarbageCollectorMXBean b : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            n += Math.max(0, b.getCollectionCount());
        }
        return n;
    }

    /** Runs a core job through the work runner and waits for it; on a timeout, says how far it got. */
    private Stepper.Status runJob(String name, Stepper job) throws Exception {
        CompletableFuture<Stepper.Status> f = new CompletableFuture<>();
        long[] seen = {0, -1, -1, 0, 0, 0};
        Stepper watched = new Stepper() {
            @Override
            public Status step(halsmapper.core.work.Slice slice) {
                seen[0]++;
                long gc0 = collections();
                long t0 = System.nanoTime();
                Status st = job.step(new halsmapper.core.work.Slice() {
                    @Override
                    public boolean expired() {
                        return slice.expired();
                    }

                    @Override
                    public void progress(long done, long total) {
                        seen[1] = done;
                        seen[2] = total;
                        slice.progress(done, total);
                    }

                    @Override
                    public long microsLeft() {
                        return slice.microsLeft();
                    }

                    @Override
                    public boolean workersAvailable() {
                        return slice.workersAvailable();
                    }

                    @Override
                    public boolean workerRoom() {
                        return slice.workerRoom();
                    }

                    @Override
                    public Object result() {
                        return slice.result();
                    }
                });
                long us = (System.nanoTime() - t0) / 1000;
                seen[3] = Math.max(seen[3], us);
                if (collections() != gc0) {
                    // The collector ran during the step: its pause is in the step's time, but not the job's doing.
                    seen[4]++;
                    seen[5] = Math.max(seen[5], us);
                }
                gameMicros.addAndGet(us);
                return st;
            }

            @Override
            public String failure() {
                return job.failure();
            }

            /** Times each computation on its worker (the survey's analysis and stitching). */
            @Override
            public Supplier<Object> computation() {
                Supplier<Object> work = job.computation();
                if (work == null) return null;
                return () -> {
                    long t0 = System.nanoTime();
                    try {
                        return work.get();
                    } finally {
                        computeMicros.addAndGet((System.nanoTime() - t0) / 1000);
                        computes.incrementAndGet();
                    }
                };
            }
        };
        String refused = m.submit("selftest " + name, WorkRunner.Priority.INTERACTIVE, world, null, watched, f::complete);
        if (refused != null) throw new AssertionError("refused: " + refused);
        Stepper.Status st;
        try {
            st = f.get(JOB_TIMEOUT_S, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new AssertionError("not done after " + JOB_TIMEOUT_S + " s: " + seen[0] + " steps, progress " + seen[1] + "/" + seen[2]
                + ", longest step " + seen[3] + " us; runner: " + m.runner().describe());
        }
        log.accept("SELFTEST   job " + name + ": " + seen[0] + " steps, longest " + seen[3] + " us"
            + (seen[4] == 0 ? "" : "; " + seen[4] + " with a collection (longest " + seen[5] + " us)")
            + (job instanceof halsmapper.core.dnc.DncJob ? "; parts: " + ((halsmapper.core.dnc.DncJob) job).timings() : "")
            + (job instanceof halsmapper.core.survey.SurveyJob ? "; parts: " + ((halsmapper.core.survey.SurveyJob) job).timings() : "")
            + (job instanceof halsmapper.core.survey.AreaJob ? "; parts: " + ((halsmapper.core.survey.AreaJob) job).timings() : "")
            + (job instanceof HuntCreateJob ? "; parts: " + ((HuntCreateJob) job).timings() : ""));
        if (st == null) throw new AssertionError("cancelled");
        return st;
    }

    /** The area's records when the last graph was done. */
    private long graphFrom;

    private long signature(int cx0, int cz0, int cx1, int cz1) {
        synchronized (m.lock) {
            return m.world(world).surveyStore.signature(cx0, cz0, cx1, cz1);
        }
    }

    /**
     * One area through the survey (V1.1 §2.9): cold chunks surveyed (copy on the world thread, analysis on a
     * worker), then stitched. Reports wall time, world-thread time per chunk, worker time per chunk and the
     * chunks an hour one worker would survey at that rate.
     */
    private String survey(int cx0, int cz0, int cx1, int cz1, boolean expectCached) throws Exception {
        halsmapper.core.survey.Survey sv;
        synchronized (m.lock) {
            sv = m.surveys.forWorld(world);
        }
        expect(sv != null, "no survey (config survey=false?)");
        halsmapper.core.survey.AreaJob a;
        synchronized (m.lock) {
            a = new halsmapper.core.survey.AreaJob(sv, cx0, cz0, cx1, cz1, m.surveys.noWorkers());
        }
        gameMicros.set(0);
        computeMicros.set(0);
        computes.set(0);
        long t0 = System.nanoTime();
        Stepper.Status st = runJob("survey " + cx0 + "," + cz0 + ".." + cx1 + "," + cz1, a);
        long wall = (System.nanoTime() - t0) / 1_000_000;
        expect(st == Stepper.Status.DONE, "status " + st + " " + a.failure());
        long was = graphFrom;
        graphFrom = signature(cx0, cz0, cx1, cz1);
        if (expectCached && !a.fromCache()) {
            // Told apart by the caller: with the same records as last time, the cache should have answered.
            throw new AssertionError("expected the cached graph (" + a.coldChunks() + " chunks to survey; records " + (was == graphFrom ? "as" : "changed since")
                + " when the last one was done)");
        }
        int cold = a.coldChunks();
        long game = gameMicros.get(), work = computeMicros.get();
        long perChunkWork = cold == 0 ? 0 : work / Math.max(1, computes.get() - 1) / 1000; // last compute is the stitch
        int nodes;
        synchronized (m.lock) {
            nodes = a.network().nodeCount();
        }
        return wall + " ms wall; " + cold + " chunks surveyed; world thread " + game / 1000 + " ms (" + (cold == 0 ? 0 : game / cold / 1000)
            + " ms/chunk); workers " + work / 1000 + " ms over " + computes.get() + " computations (~" + perChunkWork
            + " ms/chunk, ~" + (perChunkWork == 0 ? 0 : 3_600_000 / perChunkWork) + " chunks/hour on one worker); "
            + nodes + " nodes; records " + sv.store.count();
    }

    /** An Easy hunt at the centre, on the survey's graph within 96 blocks (as {@code /hm hunt} makes one). */
    private Hunt surveyedHunt(String tag) throws Exception {
        halsmapper.core.survey.AreaJob area;
        synchronized (m.lock) {
            area = halsmapper.core.survey.AreaJob.around(m.surveys.forWorld(world), centre.x, centre.z, 96, m.surveys.noWorkers());
        }
        long t0 = System.nanoTime();
        Stepper.Status sa = runJob("hunt area " + tag, area);
        expect(sa == Stepper.Status.DONE, "area " + sa + " " + area.failure());
        long areaMs = (System.nanoTime() - t0) / 1_000_000;
        HuntCreateJob job;
        synchronized (m.lock) {
            WorldState ws = m.world(world);
            HuntCreateJob.Request req = new HuntCreateJob.Request();
            req.id = "selftest-" + tag + "-" + Long.toHexString(System.currentTimeMillis());
            req.world = world;
            req.player = UUID.nameUUIDFromBytes("selftest".getBytes()).toString();
            req.start = centre;
            req.mode = HuntMode.EASY;
            req.nowMs = System.currentTimeMillis();
            req.surface = ws.surface();
            req.settings = m.hunts != null ? m.hunts.settings().copy() : new halsmapper.core.hunt.HuntSettings();
            req.settings.radius = 96;
            job = new HuntCreateJob(ws.chunks, area.network(), m.lang, req);
        }
        long t1 = System.nanoTime();
        Stepper.Status st = runJob("hunt " + tag, job);
        expect(st == Stepper.Status.DONE, "status " + st + " " + job.failure());
        log.accept("SELFTEST   hunt " + tag + ": area " + areaMs + " ms (" + area.coldChunks() + " cold chunks, cached "
            + area.fromCache() + "), hunt " + (System.nanoTime() - t1) / 1_000_000 + " ms");
        return job.hunt();
    }

    /**
     * Test runs only ({@code -Dhalsmapper.siteCheck=<x>,<y>,<z>[;...][|minDistance,radius]}): the Treasure Hunt quest's
     * site query from each point, through the API as QuestGenerator asks it (HM-D045). Lines start "SITECHECK"; the
     * reasons for an empty answer are in the "places:" log line.
     */
    private void siteCheck(String arg) throws Exception {
        Places p = HalsMapperApi.places("Hledjolf:QuestGenerator").orElse(null);
        if (p == null) {
            log.accept("SITECHECK no places API");
            return;
        }
        int minD = 48, radius = 96;
        String[] parts = arg.split("[|]");
        if (parts.length > 1) {
            String[] b = parts[1].split(",");
            minD = Integer.parseInt(b[0].trim());
            radius = Integer.parseInt(b[1].trim());
        }
        for (String one : parts[0].split(";")) {
            String[] a = one.split(",");
            Pos at = new Pos(Integer.parseInt(a[0].trim()), Integer.parseInt(a[1].trim()), Integer.parseInt(a[2].trim()));
            Map<String, Object> q = new LinkedHashMap<>();
            q.put("kind", List.of("chamber", "deadEnd"));
            q.put("radius", radius);
            q.put("minDistance", minD);
            q.put("depth", Map.of("min", 6, "max", 60));
            q.put("fromEntrance", Map.of("min", 1));
            q.put("dry", true);
            q.put("reachable", true);
            q.put("limit", 8);
            q.put("orSurface", true);
            // The chest's spot reads live blocks, as around a player: load and pin the area first (headless, nobody's
            // there and every cell reads as unknown), as huntCheck does.
            String vs = System.getProperty("halsmapper.viewSphere");
            if (vs != null && !vs.isEmpty()) {
                viewSphere(at, Integer.parseInt(vs.trim()));
            } else {
                loadAround(at);
            }
            long t0 = System.nanoTime();
            PollResult r = await(p, p.findSites(apiPos(at), q));
            StringBuilder b = new StringBuilder();
            if (r.sites() != null) {
                for (SiteResult s : r.sites()) {
                    hledjolf.halsmapper.api.Pos sp = s.pos();
                    b.append(s.kind()).append(" ").append(sp.x()).append(",").append(sp.y()).append(",").append(sp.z())
                        .append(" walk ").append(s.distance()).append(" depth ").append(s.depth()).append("; ");
                }
            }
            log.accept("SITECHECK from " + at + " (" + minD + "-" + radius + "): " + r.status() + " "
                + (r.reason() == null ? "" : r.reason() + " ") + (System.nanoTime() - t0) / 1_000_000 + " ms " + b);
            if (r.sites() == null || r.sites().isEmpty()) continue;
            // Then the quest's path alias, as QuestGenerator build P asks it: Easy's query, the next site when a route is
            // none, three sites in all (HM-D050).
            boolean got = false;
            for (int k = 0; k < Math.min(3, r.sites().size()) && !got; k++) {
                got = routeLine(p, at, r.sites().get(k).site(), "site " + (k + 1));
            }
            if (!got) log.accept("SITECHECK no route to any of the first three sites");
        }
    }

    /** The quest's Easy route query (treasure-hunt.json, 2026-11-18). */
    private static Map<String, Object> easyRoute() {
        Map<String, Object> rq = new LinkedHashMap<>();
        rq.put("outward", "prefer");
        rq.put("checkpoints", 4);
        rq.put("maxLength", 300);
        rq.put("end", "placement");
        rq.put("mode", "easy");
        return rq;
    }

    /** One route, logged: length, overland waypoints, checkpoints, retraces, the chest's spot. True when it's ok. */
    private boolean routeLine(Places p, Pos at, SiteRef to, String label) throws Exception {
        PollResult rr = await(p, p.findRoute(apiPos(at), to, easyRoute()));
        StringBuilder b = new StringBuilder("SITECHECK route from " + at + " to " + to.pos() + " (" + label + "): " + rr.status());
        if (rr.route() != null) {
            RouteResult rt = rr.route();
            int over = 0, maxGapSeen = 0;
            hledjolf.halsmapper.api.Pos prev = apiPos(at);
            for (hledjolf.halsmapper.api.RouteNode n : rt.nodes()) {
                if (n.overland() && (n.site() == null || n.site().id() == null)) over++;
                int dx = n.pos().x() - prev.x(), dy = n.pos().y() - prev.y(), dz = n.pos().z() - prev.z();
                maxGapSeen = Math.max(maxGapSeen, (int) Math.round(Math.sqrt((double) dx * dx + dy * dy + dz * dz)));
                prev = n.pos();
            }
            b.append(", ").append(rt.length()).append(" long, ").append(rt.nodes().size()).append(" checkpoints (")
                .append(over).append(" overland waypoints), widest gap ").append(maxGapSeen).append(" straight, retraces ")
                .append(rt.retraces()).append(", chest at ").append(rt.nodes().get(rt.nodes().size() - 1).pos());
            // Contract 1.1: the trail's size and its widest gap (at most 6).
            int trailGap = 0;
            for (int i = 1; i < rt.trail().size(); i++) {
                hledjolf.halsmapper.api.Pos u = rt.trail().get(i - 1), v = rt.trail().get(i);
                int dx = v.x() - u.x(), dy = v.y() - u.y(), dz = v.z() - u.z();
                trailGap = Math.max(trailGap, (int) Math.ceil(Math.sqrt((double) dx * dx + dy * dy + dz * dz)));
            }
            b.append(", trail ").append(rt.trail().size()).append(" points, widest ").append(trailGap);
        }
        log.accept(b.toString());
        if (rr.route() != null && System.getProperty("halsmapper.routeNodes") != null) {
            for (hledjolf.halsmapper.api.RouteNode n : rr.route().nodes()) {
                log.accept("SITECHECK   " + n.kind() + " " + n.pos().x() + "," + n.pos().y() + "," + n.pos().z() + " overland " + n.overland()
                    + " fromStart " + n.distanceFromStart() + (n.site() == null || n.site().id() == null ? "" : " " + n.site().id()));
            }
        }
        return rr.status() == PollStatus.OK;
    }

    /**
     * Test runs only ({@code -Dhalsmapper.routeCheck=<fx>,<fy>,<fz>><tx>,<ty>,<tz>[;...]}): the quest's Easy route from
     * one point to a position (no site id), as a route alias asks it. Lines start "SITECHECK route".
     */
    private void routeCheck(String arg) throws Exception {
        Places p = HalsMapperApi.places("Hledjolf:QuestGenerator").orElse(null);
        if (p == null) {
            log.accept("SITECHECK no places API");
            return;
        }
        for (String one : arg.split(";")) {
            String[] ends = one.split(">");
            String[] a = ends[0].split(","), t = ends[1].split(",");
            Pos at = new Pos(Integer.parseInt(a[0].trim()), Integer.parseInt(a[1].trim()), Integer.parseInt(a[2].trim()));
            Pos to = new Pos(Integer.parseInt(t[0].trim()), Integer.parseInt(t[1].trim()), Integer.parseInt(t[2].trim()));
            loadAround(at);
            routeLine(p, at, SiteRef.at(apiPos(to)), "position");
        }
    }

    /**
     * Test runs only ({@code -Dhalsmapper.walkCheck=<fx>,<fy>,<fz>><tx>,<ty>,<tz>[;...]}): what {@code /hm route to}
     * answers, through the job it runs. A y of {@code g} stands on the ground. Each is asked twice (the second finds the
     * ground surveyed). Lines start "WALKCHECK", and count the points that are in rock.
     */
    private void walkCheck(String arg) throws Exception {
        for (String one : arg.split(";")) {
            String[] e = one.split(">");
            Pos from = walkEnd(e[0]), to = walkEnd(e[1]);
            for (int round = 1; round <= 2; round++) {
                halsmapper.core.places.WalkRoute job;
                synchronized (m.lock) {
                    WorldState ws = m.world(world);
                    job = new halsmapper.core.places.WalkRoute(ws.chunks, ws.name, ws.surface(), m.surveys,
                        halsmapper.core.network.NetworkParams.parse(Resources.text("halsmapper/network.json")), from, to);
                }
                long t0 = System.nanoTime();
                runJob("walk check", job);
                long ms = (System.nanoTime() - t0) / 1_000_000;
                String what = "WALKCHECK " + from + " > " + to + " in " + ms + " ms: ";
                if (job.legs().isEmpty()) {
                    log.accept(what + "no way");
                    continue;
                }
                log.accept(what + halsmapper.hytale.command.HmCommand.routeWords(m.lang, job));
                if (round == 2) continue;
                for (halsmapper.core.places.WalkRoute.Leg leg : job.legs()) {
                    List<Pos> line = leg.route.polyline;
                    String rock = onWorld(() -> {
                        halsmapper.core.world.WorldView v;
                        synchronized (m.lock) {
                            v = new halsmapper.core.world.WorldView(m.world(world).chunks);
                        }
                        int in = 0, unknown = 0;
                        for (Pos p : line) {
                            if (!v.isKnown(p.x, p.y, p.z)) unknown++;
                            else if (!v.isOpen(p.x, p.y, p.z)) in++;
                        }
                        return in + " in rock, " + unknown + " not loaded";
                    });
                    log.accept("WALKCHECK   " + (leg.overland() ? "ground" : "caves") + " " + line.get(0) + " > " + line.get(line.size() - 1)
                        + ", " + leg.route.length + " paces, " + line.size() + " points: " + rock);
                }
            }
        }
    }

    private Pos walkEnd(String s) throws Exception {
        String[] a = s.split(",");
        int x = Integer.parseInt(a[0].trim()), z = Integer.parseInt(a[2].trim());
        boolean onGround = a[1].trim().equals("g");
        loadAround(new Pos(x, 0, z));
        return new Pos(x, onGround ? onWorld(() -> ground(x, z)) + 1 : Integer.parseInt(a[1].trim()), z);
    }

    /**
     * Test runs only ({@code -Dhalsmapper.viewSphere=<r>}): loads what Hytale 0.8.1 loads for a player standing at
     * {@code at} with a view radius of r sections, a sphere of sections, and pins it. Then, unless
     * {@code -Dhalsmapper.viewSphereFill=0}, runs {@link halsmapper.hytale.world.WholeColumns} for that sphere once a
     * second for the rest of the run, as the plugin does for a real player (CD-271). Lines start "VIEWSPHERE".
     */
    private void viewSphere(Pos at, int r) throws Exception {
        ChunkStore cs = w.getChunkStore();
        com.hypixel.hytale.server.core.universe.world.storage.ViewSphere v =
            new com.hypixel.hytale.server.core.universe.world.storage.ViewSphere(at.x >> 5, at.y >> 5, at.z >> 5, r * r);
        List<CompletableFuture<Ref<ChunkStore>>> loads = new ArrayList<>();
        List<int[]> cols = new ArrayList<>();
        int sections = 0, top = halsmapper.hytale.world.HytaleChunks.SECTIONS - 1;
        for (int cx = v.x() - r; cx <= v.x() + r; cx++) {
            for (int cz = v.z() - r; cz <= v.z() + r; cz++) {
                int h = v.columnHalfHeight(cx, cz);
                if (h < 0) continue;
                cols.add(new int[] {cx, cz});
                final int fx = cx, fz = cz;
                loads.add(onWorld(() -> cs.getChunkReferenceAsync(ChunkUtil.indexChunk(fx, fz))));
                for (int sy = Math.max(0, v.y() - h); sy <= Math.min(top, v.y() + h); sy++) {
                    final int fy = sy;
                    loads.add(onWorld(() -> halsmapper.hytale.world.HytaleChunks.loadSection(w, fx, fy, fz, 0)));
                    sections++;
                }
            }
        }
        for (CompletableFuture<Ref<ChunkStore>> f : loads) pinned.add(f.get(120, TimeUnit.SECONDS));
        onWorld(() -> keepLoaded(cs, true));
        WorldState ws;
        synchronized (m.lock) {
            ws = m.world(world);
        }
        Supplier<Integer> whole = () -> {
            int n = 0;
            for (int[] c : cols) if (ws.chunks.isLoaded(c[0], c[1])) n++;
            return n;
        };
        log.accept("VIEWSPHERE r " + r + " at section " + v.x() + "," + v.y() + "," + v.z() + ": " + cols.size() + " columns, "
            + sections + " sections; whole columns " + onWorld(whole));
        if ("0".equals(System.getProperty("halsmapper.viewSphereFill"))) return;
        List<com.hypixel.hytale.server.core.universe.world.storage.ViewSphere> one = List.of(v);
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    onWorld(() -> {
                        ws.columns.round(one);
                        return null;
                    });
                    Thread.sleep(1000);
                } catch (Exception e) {
                    return;
                }
            }
        }, "halsmapper-viewsphere");
        t.setDaemon(true);
        t.start();
        long t0 = System.currentTimeMillis();
        int n = 0;
        while (System.currentTimeMillis() - t0 < 60_000 && (n = onWorld(whole)) < cols.size()) Thread.sleep(500);
        log.accept("VIEWSPHERE whole columns " + n + " of " + cols.size() + " after " + (System.currentTimeMillis() - t0)
            + " ms; " + ws.columns.loadedByUs() + " sections loaded to fill them");
    }

    /** Loads and pins 9x9 chunks around a point: the chest's spot reads live blocks, as around a player. */
    private void loadAround(Pos at) throws Exception {
        ChunkStore cs = w.getChunkStore();
        int ccx = Math.floorDiv(at.x, 32), ccz = Math.floorDiv(at.z, 32);
        List<CompletableFuture<Ref<ChunkStore>>> loads = new ArrayList<>();
        for (int cx = ccx - 4; cx <= ccx + 4; cx++) {
            for (int cz = ccz - 4; cz <= ccz + 4; cz++) {
                final int fx = cx, fz = cz;
                loads.add(onWorld(() -> cs.getChunkReferenceAsync(ChunkUtil.indexChunk(fx, fz)))); loads.addAll(onWorld(() -> sections(cs, fx, fz)));
            }
        }
        for (CompletableFuture<Ref<ChunkStore>> f : loads) pinned.add(f.get(120, TimeUnit.SECONDS));
        onWorld(() -> keepLoaded(cs, true));
    }

    private PollResult await(Places p, Handle h) throws Exception {
        long end = System.currentTimeMillis() + JOB_TIMEOUT_S * 1000;
        while (System.currentTimeMillis() < end) {
            PollResult r = p.poll(h);
            if (r.status().done()) return r;
            Thread.sleep(200);
        }
        throw new AssertionError("handle " + h.id() + " still pending");
    }

    private hledjolf.halsmapper.api.Pos apiPos(Pos p) {
        return new hledjolf.halsmapper.api.Pos(world, p.x, p.y, p.z);
    }

    private Clock clock() {
        return new Clock() {
            @Override
            public long nowMillis() {
                return System.currentTimeMillis();
            }

            @Override
            public long tick() {
                return w.getTick();
            }
        };
    }

    /** Highest solid, non-plant, non-wood cell in a column (blocks the scripted edits sit on). */
    private int ground(int x, int z) {
        WorldState ws;
        synchronized (m.lock) {
            ws = m.world(world);
        }
        halsmapper.core.world.WorldView v = new halsmapper.core.world.WorldView(ws.chunks);
        for (int y = v.maxY(); y >= v.minY(); y--) {
            halsmapper.core.blocks.BlockInfo b = v.info(x, y, z);
            if (b != null && halsmapper.core.world.Heightmap.isTerrain(b)) return y;
        }
        return 64;
    }

    private final List<Ref<ChunkStore>> pinned = new ArrayList<>();

    /**
     * Hytale 0.8.1 loads sections apart from their column, in a sphere around each player: with none, a column's sections
     * are asked for one by one. On the world's thread.
     */
    private static List<CompletableFuture<Ref<ChunkStore>>> sections(ChunkStore cs, int cx, int cz) {
        List<CompletableFuture<Ref<ChunkStore>>> out = new ArrayList<>();
        out.addAll(halsmapper.hytale.world.HytaleChunks.loadColumn(cs.getWorld(), cx, cz, 0));
        return out;
    }

    /** Adds or removes a keep-loaded hold on every pinned chunk and section. On the world's thread. Returns how many chunks. */
    private int keepLoaded(ChunkStore cs, boolean keep) {
        int n = 0;
        for (Ref<ChunkStore> r : pinned) {
            if (r == null || !r.isValid()) continue;
            WorldChunk c = cs.getStore().getComponent(r, WorldChunk.getComponentType());
            if (c != null) {
                if (keep) c.addKeepLoaded(); else c.removeKeepLoaded();
                n++;
                continue;
            }
            com.hypixel.hytale.server.core.universe.world.chunk.section.ChunkSection s =
                cs.getStore().getComponent(r, com.hypixel.hytale.server.core.universe.world.chunk.section.ChunkSection.getComponentType());
            if (s != null) {
                if (keep) s.addKeepLoaded(); else s.removeKeepLoaded();
            }
        }
        return n;
    }

    /**
     * A stand-in player walks east at a player's running pace, with the ground loaded around it as a view would, while the
     * survey, the generator reader, the landmark rounds and the minute's save run as they do in play. Fails on any hold of
     * our lock over the limit, unless the garbage collector ran in it. The first 30 seconds (classes loading, regions read)
     * don't count. A plain thread that only spins for 2 ms at a time runs beside it: when its spins stretch too, a long hold
     * is the machine's load, not our work.
     */
    private String lockWalk(String arg) throws Exception {
        String[] a = arg.split(",");
        int seconds = Integer.parseInt(a[0].trim()), x0 = a.length > 2 ? Integer.parseInt(a[1].trim()) : 0, z = a.length > 2 ? Integer.parseInt(a[2].trim()) : 0;
        final int view = 5;
        java.util.Set<Long> asked = new java.util.HashSet<>();
        m.holds.watching = true;
        long[] spins = {0, 0, 0};
        Thread control = new Thread(() -> {
            try {
                while (m.standIn != null || spins[0] == 0) {
                    long t0 = System.nanoTime(), took;
                    while ((took = System.nanoTime() - t0) < 2_000_000) Thread.onSpinWait();
                    spins[0]++;
                    if (took > halsmapper.hytale.work.Holds.LIMIT_MS * 1_000_000) spins[1]++;
                    spins[2] = Math.max(spins[2], took);
                    Thread.sleep(20);
                }
            } catch (InterruptedException e) {
                // The walk is over.
            }
        }, "HalsMapper-selftest-control");
        control.setDaemon(true);
        try {
            for (int t = 0; t < seconds; t++) {
                if (t == 30) {
                    m.holds.clear();
                    control.start();
                }
                int x = x0 + (int) (t * 5.5);
                Integer ground = m.generator.groundHeight(world, x, z);
                m.standIn = new Pos(x, (ground == null ? 120 : ground) + 2, z);
                int cx = x >> 5, cz = z >> 5;
                List<int[]> load = new ArrayList<>();
                for (int dx = -view; dx <= view; dx++)
                    for (int dz = -view; dz <= view; dz++)
                        if (asked.add((((long) (cx + dx)) << 32) ^ ((cz + dz) & 0xffffffffL))) load.add(new int[] {cx + dx, cz + dz});
                if (!load.isEmpty()) onWorld(() -> {
                    for (int[] c : load) sections(w.getChunkStore(), c[0], c[1]);
                    return null;
                });
                if (t % 60 == 59) for (String l : m.holds.report()) log.accept("SELFTEST   lock, " + (t + 1) + " s: " + l);
                Thread.sleep(1000);
            }
        } finally {
            m.standIn = null;
        }
        log.accept("SELFTEST   load: " + spins[1] + " of " + spins[0] + " spins of 2 ms by a plain thread took over " + halsmapper.hytale.work.Holds.LIMIT_MS
            + " ms, longest " + spins[2] / 1000 + " us");
        List<String> report = m.holds.report();
        for (String l : report) log.accept("SELFTEST   lock: " + l);
        for (String l : m.holds.longOnes()) log.accept("SELFTEST   long hold: " + l);
        WorldState s;
        synchronized (m.lock) {
            s = m.world(world);
        }
        String did = seconds + " s, " + asked.size() + " chunks loaded, " + s.surveyStore.count() + " surveyed, " + m.generator.kept(world).size() + " placements";
        expect(report.stream().anyMatch(l -> l.startsWith("survey")) && report.stream().anyMatch(l -> l.startsWith("landmarks")), "no survey or landmark job ran (" + did + ")");
        // A thread that only spins is held up too on a loaded machine: then a long hold says nothing about our work.
        expect(spins[1] * 1000 <= spins[0] * 5, "NO VERDICT, the machine was loaded: " + spins[1] + " of " + spins[0] + " control spins ran long (" + did + ")");
        List<String> broken = m.holds.broken("the minute's save");
        expect(broken.isEmpty(), broken + " (" + did + ")");
        return did;
    }

    private void run() {
        try {
            Universe u = Universe.get();
            w = u == null ? null : u.getDefaultWorld();
            if (w == null) {
                log.accept("SELFTEST FAIL no default world");
                return;
            }
            world = w.getName();
            String hc = System.getProperty("halsmapper.huntCheck");
            if (hc != null && !hc.isEmpty()) {
                huntCheck(hc);
                return;
            }
            String timing = System.getProperty("halsmapper.huntTiming");
            if (timing != null && !timing.isEmpty()) {
                huntTiming(timing);
                return;
            }
            String report = System.getProperty("halsmapper.caveReport");
            if (report != null && !report.isEmpty()) {
                caveReport(report);
                return;
            }
            log.accept("SELFTEST INFO quest generator loaded: " + halsmapper.hytale.command.HmCommand.questGeneratorLoaded()
                + " (/hm hunt starts " + halsmapper.hytale.command.HmCommand.TREASURE_HUNT_QUEST + " when true)");
            String rc = System.getProperty("halsmapper.routeCheck");
            if (rc != null && !rc.isEmpty()) {
                routeCheck(rc);
                String scAlso = System.getProperty("halsmapper.siteCheck");
                if (scAlso == null || scAlso.isEmpty()) return;
            }
            String sc = System.getProperty("halsmapper.siteCheck");
            if (sc != null && !sc.isEmpty()) {
                siteCheck(sc);
                return;
            }
            String dc = System.getProperty("halsmapper.describeCheck");
            if (dc != null && !dc.isEmpty()) {
                describeCheck(dc);
                return;
            }
            // -Dhalsmapper.census=<radius>[,cx,cz]: a census of ground made new, as /hm census <radius> new does.
            String cen = System.getProperty("halsmapper.census");
            if (cen != null && !cen.isEmpty()) {
                census(cen);
                return;
            }
            // -Dhalsmapper.p18=<radius in chunks>[,cx,cz]: probe P18's headless half, on the generator only.
            String p18 = System.getProperty("halsmapper.p18");
            if (p18 != null && !p18.isEmpty()) {
                new P18Probe(w, log).run(p18);
                return;
            }
            String wc = System.getProperty("halsmapper.walkCheck");
            if (wc != null && !wc.isEmpty()) {
                walkCheck(wc);
                return;
            }
            // -Dhalsmapper.lockWalk=<seconds>[,x,z]: a stand-in player walks east while our lock is watched.
            String walk = System.getProperty("halsmapper.lockWalk");
            if (walk != null && !walk.isEmpty()) {
                check("no work of ours holds the lock for long", () -> lockWalk(walk));
                log.accept("SELFTEST DONE " + passed + "/" + total + " passed");
                return;
            }
            String dump = System.getProperty("halsmapper.dumpNodes");
            if (dump != null && !dump.isEmpty()) {
                dumpNodes(dump);
                return;
            }
            ChunkStore cs = w.getChunkStore();
            long t0 = System.nanoTime();
            List<CompletableFuture<Ref<ChunkStore>>> loads = new ArrayList<>();
            for (int cx = -LOAD_RADIUS; cx <= LOAD_RADIUS; cx++) {
                for (int cz = -LOAD_RADIUS; cz <= LOAD_RADIUS; cz++) {
                    final int fx = cx, fz = cz;
                    loads.add(onWorld(() -> cs.getChunkReferenceAsync(ChunkUtil.indexChunk(fx, fz)))); loads.addAll(onWorld(() -> sections(cs, fx, fz)));
                }
            }
            for (CompletableFuture<Ref<ChunkStore>> f : loads) pinned.add(f.get(120, TimeUnit.SECONDS));
            // With no player near, the world unloads idle chunks within a minute: pin them for the test.
            int kept = onWorld(() -> keepLoaded(cs, true));
            log.accept("SELFTEST loaded " + loads.size() + " chunks (" + kept + " pinned) in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
            centre = onWorld(() -> {
                int y = ground(16, 16) + 1;
                halsmapper.core.world.WorldView v;
                synchronized (m.lock) {
                    v = new halsmapper.core.world.WorldView(m.world(world).chunks);
                }
                while (y < v.maxY() - 2 && !(v.isOpen(16, y, 16) && v.isOpen(16, y + 1, 16))) y++;
                return new Pos(16, y, 16);
            });
            log.accept("SELFTEST centre " + centre);
            checks();
        } catch (Throwable e) {
            log.accept("SELFTEST FAIL setup: " + e + " at " + Mapper.where(e));
        } finally {
            try {
                if (w != null && !pinned.isEmpty()) onWorld(() -> keepLoaded(w.getChunkStore(), false));
            } catch (Exception e) {
                log.accept("SELFTEST couldn't unpin chunks: " + e);
            }
        }
        log.accept("SELFTEST DONE " + passed + "/" + total + " passed");
    }

    private void checks() {
        Places p = HalsMapperApi.places(MOD).orElse(null);
        check("capabilities", () -> {
            expect(p != null, "no Places installed");
            Capabilities c = p.capabilities();
            expect(c.sites().contains("caveEntrance"), "sites " + c.sites());
            expect(c.routeTrail() && c.huntStarter(), "1.1: route.trail " + c.routeTrail() + ", huntStarter " + c.huntStarter());
            return "v" + c.version() + " sites=" + c.sites() + " prefabs=" + c.prefabs() + " route=" + c.describeRoute();
        });
        if (p == null) return;

        // Contract 1.1, section 6c: one starter, the first wins; the same one again is a no-op; unregistering frees it.
        check("hunt starter slot", () -> {
            Places other = HalsMapperApi.places("Hledjolf:SelfTestOther").orElse(null);
            expect(other != null, "no Places for a second mod");
            hledjolf.halsmapper.api.HuntStarter a = (player, mode) -> new hledjolf.halsmapper.api.StartResult(true, null);
            hledjolf.halsmapper.api.HuntStarter b = (player, mode) -> new hledjolf.halsmapper.api.StartResult(true, null);
            try {
                expect(p.registerHuntStarter(a), "the first registration was refused (is another mod's starter registered?)");
                expect(p.registerHuntStarter(a), "the same starter again was refused");
                expect(!other.registerHuntStarter(b), "a second mod's starter was taken");
                p.unregisterHuntStarter(b);
                p.unregisterHuntStarter(a);
                expect(other.registerHuntStarter(b), "the slot didn't free after unregistering");
            } finally {
                p.unregisterHuntStarter(a);
                other.unregisterHuntStarter(b);
            }
            return "first wins, second refused, freed on unregister";
        });

        check("chunk source", () -> onWorld(() -> {
            WorldState ws;
            synchronized (m.lock) {
                ws = m.world(world);
            }
            halsmapper.core.world.SectionData sd = new halsmapper.core.world.SectionData(ws.chunks.sectionSize());
            int read = 0, solid = 0;
            long t0 = System.nanoTime();
            for (int cx = -2; cx <= 2; cx++)
                for (int cz = -2; cz <= 2; cz++)
                    for (int sy = ws.chunks.minSection(); sy <= ws.chunks.maxSection(); sy++) {
                        if (!ws.chunks.read(cx, sy, cz, sd)) continue;
                        read++;
                        for (int b : sd.blocks) if (b != 0) solid++;
                    }
            long us = (System.nanoTime() - t0) / 1000;
            if (read == 0) throw new AssertionError("no section readable; isLoaded(0,0)=" + ws.chunks.isLoaded(0, 0));
            return read + " sections read in " + us + " us (" + (us / read) + " us each), " + solid + " non-air cells; isLoaded(0,0)="
                + ws.chunks.isLoaded(0, 0) + " isLoaded(40,40)=" + ws.chunks.isLoaded(40, 40);
        }));
        check("void analysis 5x5 chunks", () -> {
            halsmapper.core.network.VoidAnalysis a;
            synchronized (m.lock) {
                WorldState ws = m.world(world);
                a = new halsmapper.core.network.VoidAnalysis(new halsmapper.core.world.WorldView(ws.chunks), world, m.networkParams);
                a.add(-2, -2, 2, 2, ws.chunks.minSection(), ws.chunks.maxSection());
            }
            Stepper job = a.job();
            // Stepped here one grain at a time (in batches on the world thread) so each grain's time is known.
            List<long[]> grains = new ArrayList<>();
            Stepper.Status[] st = {Stepper.Status.CONTINUE};
            while (st[0] == Stepper.Status.CONTINUE) {
                onWorld(() -> {
                    long end = System.nanoTime() + 20_000_000L;
                    while (st[0] == Stepper.Status.CONTINUE && System.nanoTime() < end) {
                        long t0 = System.nanoTime();
                        synchronized (m.lock) {
                            st[0] = job.step(halsmapper.core.work.Slices.grains(1));
                        }
                        grains.add(new long[] {grains.size(), (System.nanoTime() - t0) / 1000});
                    }
                    return null;
                });
            }
            expect(st[0] == Stepper.Status.DONE, "status " + st[0] + " " + job.failure());
            int total = grains.size();
            List<long[]> slow = new ArrayList<>(grains);
            slow.sort((x, y) -> Long.compare(y[1], x[1]));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8 && i < slow.size(); i++) {
                sb.append(" #").append(slow.get(i)[0] - total).append('=').append(slow.get(i)[1] / 1000).append("ms");
            }
            log.accept("SELFTEST   voids: " + total + " grains, slowest (index from the end):" + sb);
            synchronized (m.lock) {
                halsmapper.core.network.Network n = a.network();
                // Into the places cache, so describeSite by node id and describeRoute work from it even if a
                // findSites below can't finish inside its 30 s.
                m.networks.put(world, n);
                halsmapper.core.network.Node best = null;
                for (halsmapper.core.network.Node node : n.nodes()) {
                    if (node.type != halsmapper.core.network.NodeType.CHAMBER || node.provisional) continue;
                    Pos at = node.floor != null ? node.floor : node.pos;
                    if (best == null || at.dist2(centre) < (best.floor != null ? best.floor : best.pos).dist2(centre)) best = node;
                }
                if (best != null) {
                    Pos at = best.floor != null ? best.floor : best.pos;
                    networkSite = new SiteRef(best.id, apiPos(at));
                }
                Map<String, Integer> types = new java.util.TreeMap<>();
                for (halsmapper.core.network.Node node : n.nodes()) types.merge(node.type.id(), 1, Integer::sum);
                return n.nodeCount() + " nodes " + types + ", " + n.edgeCount() + " edges";
            }
        });
        check("survey 5x5 cold", () -> survey(-2, -2, 2, 2, false));
        check("survey 5x5 cached", () -> {
            // The background survey may still store a chunk of its own in here, even while the graph is being made: then it's
            // rightly made again. With nothing changing any more, the cache must answer.
            for (int i = 0; ; i++) {
                try {
                    return survey(-2, -2, 2, 2, true);
                } catch (AssertionError e) {
                    if (i == 4 || !String.valueOf(e.getMessage()).startsWith("expected the cached graph")) throw e;
                    log.accept("SELFTEST   " + e.getMessage() + "; asking again");
                }
            }
        });
        check("survey r96 new ground", () -> {
            // 400 blocks out: never loaded, so every chunk comes from the generator (V1.1 §2.9.4).
            int s = 32, r = 96, x = 400, z = 400;
            return survey(Math.floorDiv(x - r, s), Math.floorDiv(z - r, s), Math.floorDiv(x + r, s), Math.floorDiv(z + r, s), false);
        });
        check("findSites caveEntrance r64", () -> sites(p, "caveEntrance", 64));
        check("findSites chamber r48", () -> sites(p, "chamber", 48));
        check("findPrefabs r96", () -> prefabs(p));
        check("describeSite", () -> {
            SiteRef ref = someSite != null ? someSite : networkSite != null ? networkSite : SiteRef.at(apiPos(centre));
            PollResult r = await(p, p.describeSite(ref, "detailed", null));
            expect(r.status() == PollStatus.OK, r.status() + " " + r.reason() + " " + r.field());
            return (ref.id() != null ? ref.id() : "here") + ": " + r.siteText().text().text();
        });
        check("describeRoute", () -> {
            SiteRef to = someSite != null ? someSite : networkSite;
            expect(to != null, "no site found to route to");
            PollResult r = await(p, p.describeRoute(apiPos(centre), to, "detailed", null));
            expect(r.status() == PollStatus.OK, r.status() + " " + r.reason() + " " + r.field());
            StringBuilder b = new StringBuilder(r.routeText().length() + " paces");
            for (int i = 0; i < r.routeText().steps().size() && i < 3; i++) b.append(" | ").append(r.routeText().steps().get(i).text().text());
            return b.toString();
        });
        check("ore finder r2", () -> {
            WorldState ws;
            FinderJob job;
            synchronized (m.lock) {
                ws = m.world(world);
                FinderQuery q = new FinderQuery(FinderKind.ORE, "any", centre).radius(2).all().asOperator();
                job = new FinderJob(q, FinderJob.finderFor(q, ws.chunks, m.lang), ws.chunks, ws.inventory, clock(), null);
            }
            Stepper.Status st = runJob("ore", job);
            expect(st == Stepper.Status.DONE, "status " + st + " " + job.failure());
            synchronized (m.lock) {
                return job.rows().size() + " rows" + (job.rows().isEmpty() ? "" : ", first: " + job.rows().get(0).label)
                    + "; sections read " + job.scan().sectionsRead() + ", not loaded " + job.scan().notLoaded().size();
            }
        });
        check("changes before edit r1", () -> {
            ChangeReport rep = changes();
            expect(rep.lines.isEmpty(), rep.lines.size() + " changes on an untouched area: " + (rep.lines.isEmpty() ? "" : rep.lines.get(0).text));
            return "nothing new; chunks " + rep.chunks.size() + " " + statuses(rep) + (rep.notices.isEmpty() ? "" : " notices " + rep.notices);
        });
        check("scripted edit", this::edit);
        check("change counter", () -> {
            // On the world thread, taking the lock there: holding it here while waiting would deadlock with a job step.
            int n = onWorld(() -> {
                synchronized (m.lock) {
                    return m.world(world).revalidate(-1, -1, 1, 1);
                }
            });
            expect(n > 0, "no section marked dirty by its change counter");
            return n + " section(s) marked dirty";
        });
        check("changes after edit r1", () -> {
            ChangeReport rep = changes();
            expect(!rep.lines.isEmpty(), "no changes found after the edit");
            boolean tunnel = false, placed = false;
            for (Cluster c : rep.clusters) {
                if (c.shape.name().equals("TUNNEL")) tunnel = true;
                if (c.group.name().equals("BUILT")) placed = true;
            }
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < rep.lines.size() && i < 3; i++) b.append(" | ").append(rep.lines.get(i).text);
            expect(tunnel && placed, "tunnel=" + tunnel + " placed=" + placed + ":" + b);
            return rep.lines.size() + " lines" + b;
        });
        check("markers", () -> {
            String owner = "test:" + MOD + ":selftest";
            MarkerResult a = p.addMarker(MarkerRequest.exact(owner, Viewers.everyone(), apiPos(centre), "Self-test", "poi"));
            expect(a.ok(), "add refused: " + a.reason() + " " + a.field());
            List<MarkerInfo> l = p.listByOwner(owner);
            expect(l.size() == 1, "listed " + l.size());
            int removed = p.removeByOwner(owner);
            expect(removed == 1 && p.listByOwner(owner).isEmpty(), "removed " + removed);
            return "added " + a.id() + ", listed, removed";
        });
        check("map markers off the world thread", this::markersOffThread);
        check("note page sends plain text", () -> {
            // The client crashes on a Set of #PageTitle.Text whose value isn't a plain string (2026-11-11). Every
            // Set the note page sends must carry a JSON string, never a message object. The game encodes a Set's
            // value as {"0": <value>}: a string is {"0": "..."}, a raw message {"0": {"RawText": "..."}}.
            var ui = new com.hypixel.hytale.server.core.ui.builder.UICommandBuilder();
            NotePage.commands(ui, "A treasure map in words", "Follow the river.\n\nwritten in a shaky hand");
            int sets = 0;
            for (var c : ui.getCommands()) {
                if (c.selector == null) continue;
                sets++;
                String d = c.data == null ? "" : c.data.trim();
                int colon = d.indexOf(':');
                String value = colon < 0 ? d : d.substring(colon + 1).trim();
                expect(value.startsWith("\""), c.selector + " sent " + d);
            }
            expect(sets == 3, "sets " + sets);
            return sets + " plain-text sets";
        });
        check("hunt create easy", () -> {
            Hunt h = surveyedHunt("a");
            createdHunt = h;
            String first = h.note == null || h.note.steps.isEmpty() ? "(no steps)" : h.note.steps.get(0);
            return "site " + h.siteId + " at " + h.sitePos + " (" + h.sitePos.distance(centre) + " blocks out), " + h.checkpoints.size()
                + " checkpoints, " + h.changes.size() + " block changes; note '" + (h.note == null ? "" : h.note.title) + "': " + first
                + (h.notice == null ? "" : "; " + h.notice);
        });
        check("hunt create on surveyed ground", () -> {
            // Surveyed ground means the hunt's whole area (96 blocks: 7 x 7 chunks, more than the 5 x 5 surveyed
            // above). Hunt "a" surveys it as a side effect; if "a" failed part way, finish it here, untimed, so this
            // check measures what V1.1 §10 asks (2026-11-11: "a" failed in strict mode and "b" surveyed 10 chunks).
            halsmapper.core.survey.AreaJob prep;
            synchronized (m.lock) {
                prep = halsmapper.core.survey.AreaJob.around(m.surveys.forWorld(world), centre.x, centre.z, 96, m.surveys.noWorkers());
            }
            expect(runJob("hunt area prep", prep) == Stepper.Status.DONE, "surveying the hunt's area: " + prep.failure());
            long t0 = System.nanoTime();
            Hunt h = surveyedHunt("b");
            long ms = (System.nanoTime() - t0) / 1_000_000;
            return ms + " ms (target under 1 s, V1.1 §10); site " + h.siteId + ", " + h.checkpoints.size() + " checkpoints";
        });
        check("hunt place, open, cancel", () -> {
            Hunt h = createdHunt;
            expect(h != null && m.hunts != null, "no hunt was created");
            halsmapper.core.hunt.BlockChange chest = h.change("chest");
            expect(chest != null, "no chest in " + h.changes);
            String placed = onWorld(() -> {
                m.hunts.startPlaced(w, h);
                halsmapper.core.world.WorldView v;
                synchronized (m.lock) {
                    v = new halsmapper.core.world.WorldView(m.world(world).chunks);
                }
                halsmapper.core.blocks.BlockInfo b = v.info(chest.pos.x, chest.pos.y, chest.pos.z);
                return b == null ? "unknown" : b.key;
            });
            expect(chest.key.equals(placed), "chest block at " + chest.pos + " is " + placed + ", not " + chest.key);
            // The chest holds the template's items (playtest 2026-11-12: it was empty). Its container exists only in
            // a ticking chunk (B-containers B7); a player nearby does that in play, the self-test asks for it.
            w.getChunkStore().getChunkSectionReferenceAtBlockAsync(chest.pos.x, chest.pos.y, chest.pos.z, 4 /* SET_TICKING */)
                .get(60, java.util.concurrent.TimeUnit.SECONDS);
            int want = 0;
            for (halsmapper.core.hunt.HuntSettings.Item it : m.hunts.settings().contents(h.mode)) want += it.count;
            int items = -1;
            for (int i = 0; i < 20 && items < want; i++) {
                if (i > 0) Thread.sleep(250);
                items = onWorld(() -> {
                    m.hunts.retryFills(w);
                    return m.hunts.itemsAt(w, chest.pos);
                });
            }
            expect(want > 0 && items == want, "chest holds " + items + " items, want " + want);
            onWorld(() -> {
                m.hunts.containerOpened(w, chest.pos, UUID.fromString(h.player));
                return null;
            });
            Hunt after = m.hunts.hunt(w, h.id);
            expect(after != null && after.status == Hunt.Status.FOUND, "status after opening: " + (after == null ? "gone" : after.status));
            boolean cancelled = onWorld(() -> m.hunts.cancel(w, h.id));
            expect(cancelled, "cancel answered false");
            return "chest " + placed + " at " + chest.pos + " holding " + items + " items; opened by the hunter: FOUND; cancelled and cleaned up";
        });
        check("hunt started and cleared by an owner key", () -> {
            // HM-D026: an outside owner (a quest instance) starts a hunt under its own key; a second start returns
            // the same hunt; clearing by the key removes it and its blocks.
            expect(m.hunts != null, "no hunts");
            Hunts.Spec sp = new Hunts.Spec();
            sp.hunter = UUID.nameUUIDFromBytes("selftest-owner".getBytes());
            sp.start = centre;
            sp.mode = HuntMode.EASY;
            sp.radius = 96;
            sp.owner = "selftest:owner#1";
            CompletableFuture<Hunts.Outcome> first = new CompletableFuture<>();
            String refused = onWorld(() -> m.hunts.start(w, sp, first::complete));
            expect(refused == null, "refused: " + refused);
            Hunts.Outcome a = first.get(JOB_TIMEOUT_S, TimeUnit.SECONDS);
            expect(a.ok(), "first start failed: " + a.failure);
            CompletableFuture<Hunts.Outcome> second = new CompletableFuture<>();
            onWorld(() -> m.hunts.start(w, sp, second::complete));
            Hunts.Outcome b = second.get(10, TimeUnit.SECONDS);
            expect(b.existing && b.hunt.id.equals(a.hunt.id), "second start made " + (b.hunt == null ? "nothing" : b.hunt.id));
            boolean cleared = onWorld(() -> m.hunts.clearFor(w, sp.owner));
            expect(cleared, "clearFor answered false");
            expect(m.hunts.hunt(w, a.hunt.id) == null, "the hunt is still listed");
            return "hunt " + a.hunt.id + " at " + a.hunt.siteId + "; second start returned it; cleared by its key";
        });
        // Hal's Mapper 1.1: landmarks at levels 2 and 3 around a stand-in player, their names, and the events' types.
        check("landmarks", this::landmarks);
        check("generator reader", this::generatorReader);
        check("placements (contract 5c)", () -> placements(p));
        if (m.landmarks.camps != null) check("camps for Proscenium", this::camps);
        if (m.landmarks.camps != null && Knowledge.loaded("Hledjolf:KnowItAll")) check("one Field Notes entry per landmark place", this::oneEntry);
        // A quest QuestGenerator loads but never offers says only "Not available on this server" in the Quest Log.
        if (halsmapper.hytale.command.HmCommand.questGeneratorLoaded()) check("our quests are offered", this::questsOffered);
        check("routed condition", this::routedCondition);
        // CD-364, WJB-013: a chunk that failed to load near a player froze the world in the column keeper.
        check("a chunk that failed to load doesn't stop the world", this::failedColumn);
        // Contract "spawners: live" (QG-087): another mod's search finds what the world has, with no /hm find before it.
        // Last: it wakes a chunk, whose grass and water then change on their own.
        check("findNearest spawner", () -> spawners(p));
    }

    private Hunt createdHunt;

    /**
     * Puts the game in the state Hal's Test Server's world froze in (CD-364): a column whose load failed and is on its
     * back-off, far from the test's ground. Then:
     * <ol>
     *   <li>the column keeper's round for a stand-in player standing in it must return, and ask for nothing there;</li>
     *   <li>the game's own section request for that column, on a spare thread, is expected to hang for good (the game
     *       runs the failure handler on the calling thread while it holds the lock the handler waits for). A hang shows
     *       the stand-in state is the real one; if the game no longer hangs, the result says so.</li>
     * </ol>
     * The spare thread stays parked, holding one section's lock at that far column, which nothing else asks for.
     */
    private String failedColumn() throws Exception {
        ChunkStore cs = w.getChunkStore();
        int cx = 1000, cz = 1000;
        long idx = ChunkUtil.indexChunk(cx, cz);
        String grid = "com.hypixel.hytale.server.core.universe.world.storage.ChunkGrid";
        Class<?> gridClass = Class.forName(grid);
        Class<?> loadState = Class.forName(grid + "$LoadState");
        Class<?> columnState = Class.forName(grid + "$ChunkLoadState");
        String injected = onWorld(() -> {
            try {
                java.lang.reflect.Field chunksF = gridClass.getDeclaredField("chunks");
                chunksF.setAccessible(true);
                Object chunks = chunksF.get(cs);
                if (chunks.getClass().getMethod("get", long.class).invoke(chunks, idx) != null) return "already known";
                java.lang.reflect.Constructor<?> c = columnState.getDeclaredConstructor(long.class);
                c.setAccessible(true);
                Object st = c.newInstance(idx);
                for (Object[] f : new Object[][] {{"throwable", new RuntimeException("stand-in for a chunk that can't be read")},
                        {"failedWhen", System.nanoTime()}, {"failedCounter", 1000}}) {
                    java.lang.reflect.Field fd = loadState.getDeclaredField((String) f[0]);
                    fd.setAccessible(true);
                    fd.set(st, f[1]);
                }
                chunks.getClass().getMethod("put", long.class, Object.class).invoke(chunks, idx, st);
                return null;
            } catch (ReflectiveOperationException e) {
                return e.toString();
            }
        });
        expect(injected == null, "couldn't stand in a failed column: " + injected);
        WorldState ws;
        synchronized (m.lock) {
            ws = m.world(world);
        }
        long askedBefore = ws.columns.asked();
        com.hypixel.hytale.server.core.universe.world.storage.ViewSphere v =
            new com.hypixel.hytale.server.core.universe.world.storage.ViewSphere(cx, 3, cz, 4);
        long t0 = System.nanoTime();
        CompletableFuture<Void> round = new CompletableFuture<>();
        w.execute(() -> {
            try {
                ws.columns.round(List.of(v));
                round.complete(null);
            } catch (Throwable e) {
                round.completeExceptionally(e);
            }
        });
        try {
            round.get(15, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new AssertionError("the keeper's round didn't return in 15 s: the world's thread is stuck");
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        long asked = onWorld(() -> ws.columns.asked()) - askedBefore;
        expect(asked == 0, "the keeper asked for " + asked + " sections of a column that isn't loaded");
        // The game's own call, on purpose and on a spare thread, to show it still hangs. section-load-check: allowed
        Thread game = new Thread(() -> cs.getChunkSectionReferenceAsync(cx, 3, cz, 0), "halsmapper-failedcolumn-game");
        game.setDaemon(true);
        game.start();
        game.join(5000);
        String gameSays = game.isAlive()
            ? "the game's own request for it hangs (as on the test server)"
            : "the game's own request for it returned (the game no longer hangs here)";
        return "keeper round " + ms + " ms, asked for nothing there; " + gameSays;
    }

    private static String statuses(ChangeReport rep) {
        Map<String, Integer> n = new LinkedHashMap<>();
        for (ChangeReport.ChunkResult r : rep.chunks) n.merge(r.status.name(), 1, Integer::sum);
        return n.toString();
    }

    private ChangeReport changes() throws Exception {
        DncJob job;
        synchronized (m.lock) {
            WorldState ws = m.world(world);
            DncSettings st = new DncSettings();
            st.ignore.clear();
            st.ignore.addAll(m.dncIgnore());
            job = new DncJob("selftest", centre, 1, ws.chunks, ws.generator, BaselineFallback.NONE, st, m.lang);
        }
        Stepper.Status s = runJob("changes", job);
        expect(s == Stepper.Status.DONE, "status " + s + " " + job.failure());
        synchronized (m.lock) {
            return job.report();
        }
    }

    /**
     * As QuestGenerator asks (QG-087), beside a real spawn marker. With no player near, the world takes an entity away
     * within a tick (P5), so the marker is placed, searched for and removed in one go on the world's thread; the search
     * is the plugin's own, as another mod's call runs it. Then once more with the marker gone.
     */
    private String spawners(Places p) throws Exception {
        expect("live".equals(p.capabilities().spawners()), "capabilities().spawners() " + p.capabilities().spawners());
        Pos spot = centre.offset(6, 0, 4);
        return onWorld(() -> {
            com.hypixel.hytale.component.Store<EntityStore> es = w.getEntityStore().getStore();
            TreeSet<String> ids = new TreeSet<>();
            for (String k : SpawnMarker.getAssetMap().getAssetMap().keySet()) if (k.contains("Skeleton")) ids.add(k);
            String id = ids.first();
            SpawnMarkerEntity marker = new SpawnMarkerEntity();
            marker.setSpawnMarker(SpawnMarker.getAssetMap().getAsset(id));
            com.hypixel.hytale.component.Holder<EntityStore> h = EntityStore.REGISTRY.newHolder();
            h.addComponent(SpawnMarkerEntity.getComponentType(), marker);
            h.addComponent(TransformComponent.getComponentType(), new TransformComponent(
                new org.joml.Vector3d(spot.x + 0.5, spot.y, spot.z + 0.5), new com.hypixel.hytale.math.vector.Rotation3f()));
            h.addComponent(com.hypixel.hytale.server.core.entity.UUIDComponent.getComponentType(),
                new com.hypixel.hytale.server.core.entity.UUIDComponent(UUID.randomUUID()));
            // An entity put in a chunk that isn't ticking is stored away with it at once: wake the column and its section.
            ChunkStore cs = w.getChunkStore();
            int cx = Math.floorDiv(spot.x, 32), cy = Math.floorDiv(spot.y, 32), cz = Math.floorDiv(spot.z, 32);
            List<Ref<ChunkStore>> wake = new ArrayList<>();
            wake.add(cs.getChunkReference(ChunkUtil.indexChunk(cx, cz)));
            wake.add(cs.getChunkSectionReference(cx, cy, cz));
            for (Ref<ChunkStore> r : wake) {
                if (r != null && r.isValid()) cs.getStore().removeComponentIfExists(r, ChunkStore.REGISTRY.getNonTickingComponentType());
            }
            Ref<EntityStore> ref = es.addEntity(h, com.hypixel.hytale.component.AddReason.SPAWN);
            expect(ref != null && ref.isValid(), "the marker wasn't placed");
            halsmapper.core.places.Answer with;
            try {
                with = askSpawners();
            } finally {
                if (ref.isValid()) es.removeEntity(ref, com.hypixel.hytale.component.RemoveReason.REMOVE);
            }
            expect(halsmapper.core.places.Answer.OK.equals(with.status), "beside a " + id + " marker: " + with.toJson());
            expect(String.valueOf(with.result).contains(id), "placed " + id + ", found " + with.result);
            halsmapper.core.places.Answer without = askSpawners();
            expect(halsmapper.core.places.Answer.NONE.equals(without.status), "with the marker gone: " + without.toJson());
            return "found the " + id + " placed beside it; none once it's gone";
        });
    }

    /** V1.1 §2.9.11: the placements around the centre, from our own reading of the generator; integrity where it's in memory. */
    private String generatorReader() throws Exception {
        System.gc();
        Thread.sleep(500);
        Runtime rt = Runtime.getRuntime();
        log.accept("SELFTEST INFO heap after GC: " + (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024) + " MB used of " + rt.maxMemory() / (1024 * 1024) + " MB");
        expect(m.generator.cannot(world) == null, "can't read: " + m.generator.cannot(world));
        long t0 = System.nanoTime();
        List<halsmapper.core.placements.Placement> found = m.generator.near(world, centre, 128).get(180, java.util.concurrent.TimeUnit.SECONDS);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        expect(found != null, "no answer");
        expect(!found.isEmpty(), "nothing within 128 blocks");
        int scenery = 0, children = 0, fitted = 0, under = 0, deepest = 0;
        List<halsmapper.core.placements.Placement> tops = new ArrayList<>();
        for (halsmapper.core.placements.Placement pl : found) {
            if (halsmapper.core.placements.Placement.scenery(pl.prefab)) {
                scenery++;
                continue;
            }
            if (pl.parent != null) children++;
            if (pl.fitted) fitted++;
            if (Boolean.TRUE.equals(pl.underground)) under++;
            deepest = Math.max(deepest, pl.depth());
            expect(found.contains(pl.outermost()), "a parent is missing from the answer: " + pl.outermost());
            if (pl.parent == null) tops.add(pl);
        }
        StringBuilder integ = new StringBuilder();
        double best = -1;
        int measured = 0;
        for (halsmapper.core.placements.Placement pl : found) {
            if (measured == 6) break;
            Double v = onWorld(() -> m.generator.integrity(world, pl));
            if (v == null) continue;
            measured++;
            best = Math.max(best, v);
            integ.append(pl.prefab).append(String.format(" %.0f%%; ", v * 100));
        }
        String status = String.join(" | ", m.generator.status());
        expect(!status.contains("another parent"), "children with another parent: " + status);
        expect(measured == 0 || best >= 0.8, "integrity on fresh ground is low: " + integ);
        return found.size() + " placements in " + ms + " ms (" + scenery + " scenery, " + tops.size() + " top, " + children + " children, deepest "
            + deepest + ", " + fitted + " fitted, " + under + " underground); integrity " + (measured == 0 ? "not measured" : integ.toString()) + " | " + status;
    }

    private String camps() throws Exception {
        Camps c = m.landmarks.camps;
        // -Dhalsmapper.campsAt=x,y,z: a known camp, for its buildings inside (V1.1 2.9.11 f).
        String at = System.getProperty("halsmapper.campsAt");
        Pos where = centre;
        if (at != null) {
            String s = at.trim();
            int a = s.indexOf(','), b2 = s.indexOf(',', a + 1);
            where = new Pos(Integer.parseInt(s.substring(0, a).trim()), Integer.parseInt(s.substring(a + 1, b2).trim()),
                Integer.parseInt(s.substring(b2 + 1).trim()));
        }
        final Pos here = where;
        int asked = onWorld(() -> {
            c.round(m.world(world), List.of(here));
            int n = c.pending();
            c.askAround(world, here, at != null ? 48 : 256, at != null ? 4 : 2);
            return n;
        });
        long until = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < until && onWorld(() -> {
            c.round(m.world(world), List.of());
            return c.pending();
        }) > 0) Thread.sleep(500);
        return asked + " camp groups asked about; see the camp lines in the log; " + c.summary();
    }

    /**
     * None of our quests is dormant except for a mod this server lacks: QuestGenerator's boot lines in its quests.log
     * (a fresh run folder has only this boot's). "No binding for hytale" is a fault in our quest file.
     */
    private String questsOffered() throws Exception {
        java.nio.file.Path f = java.nio.file.Path.of("mods", "Hledjolf_QuestGenerator", "quests.log");
        expect(java.nio.file.Files.exists(f), "no " + f.toAbsolutePath());
        List<String> dormant = new ArrayList<>(), fine = new ArrayList<>();
        for (String l : java.nio.file.Files.readAllLines(f)) {
            int i = l.indexOf("boot: dormant Hledjolf:HalsMapper/");
            if (i < 0) continue;
            String what = l.substring(i + "boot: dormant ".length());
            // Reasons are joined by ", "; take out each "needs <mod>, which isn't installed" and see what's left.
            String rest = what.substring(what.indexOf(": ") + 2);
            for (int a = rest.indexOf("needs "); a >= 0; a = rest.indexOf("needs ")) {
                int b = rest.indexOf(", which isn't installed", a);
                if (b < 0) break;
                rest = rest.substring(0, a) + rest.substring(b + ", which isn't installed".length());
            }
            if (rest.replace(",", "").isBlank()) fine.add(what);
            else dormant.add(what);
        }
        expect(dormant.isEmpty(), "dormant: " + String.join(" | ", dormant));
        return fine.isEmpty() ? "none dormant" : "dormant only for missing mods: " + String.join(" | ", fine);
    }

    /** The condition the showcase quest's steps complete on: false before, true once a way is found, and apart from "shown". */
    private String routedCondition() {
        hledjolf.conditions.api.Conditions lib = hledjolf.conditions.api.Conditions.lookup();
        String who = java.util.UUID.randomUUID().toString();
        String found = "{\"type\": \"halsmapper.routed\", \"within\": 30}", shown = "{\"type\": \"halsmapper.routed\", \"shown\": true, \"within\": 30}";
        expect(lib.validate(found).isEmpty() && lib.validate(shown).isEmpty(), "problems " + lib.validate(found) + lib.validate(shown));
        var ctx = hledjolf.conditions.api.Context.of(who);
        StringBuilder said = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            if (i > 0) m.routed.had(who, world, i == 2);
            said.append(lib.evaluate(found, ctx).answer()).append('/').append(lib.evaluate(shown, ctx).answer()).append(' ');
        }
        expect(said.toString().equals("FALSE/FALSE TRUE/FALSE TRUE/TRUE "), "found/shown before, after a way, after marking it: " + said);
        return "found/shown before, after a way, after marking it: " + said.toString().trim();
    }

    /**
     * V1.1 2.9.11 e (HM-D103): a landmark whose placement Proscenium registered keeps its locale, and a player who sees it
     * has one entry in Field Notes, the place's, not ours. Rounds until some landmark is linked (or 90 s), then a stand-in
     * player looks at it.
     */
    private String oneEntry() throws Exception {
        long until = System.currentTimeMillis() + 90_000;
        halsmapper.core.landmarks.Landmark linked = null;
        while (linked == null && System.currentTimeMillis() < until) {
            linked = onWorld(() -> {
                for (Landmarks.Listener x : m.landmarks.listeners) x.round(world);
                m.landmarks.camps.round(m.world(world), List.of());
                synchronized (m.lock) {
                    for (halsmapper.core.landmarks.Landmark l : m.landmarks.book(world).all()) if (l.locale != null && !l.destroyed) return l;
                }
                return null;
            });
            if (linked == null) Thread.sleep(1000);
        }
        int all, withPrefab;
        synchronized (m.lock) {
            all = m.landmarks.book(world).all().size();
            withPrefab = (int) m.landmarks.book(world).all().stream().filter(l -> l.prefab != null).count();
        }
        expect(linked != null, "no landmark's placement has a Proscenium locale after 90 s (" + all + " landmarks, " + withPrefab + " from prefabs)");
        final halsmapper.core.landmarks.Landmark l = linked;
        String player = "selftest-fieldnotes";
        Pos eye = l.bounds.isEmpty() ? l.pos.offset(0, 1, 0) : new Pos((l.bounds.minX + l.bounds.maxX) / 2, l.bounds.maxY + 2, (l.bounds.minZ + l.bounds.maxZ) / 2);
        halsmapper.core.landmarks.LandmarkJob job = onWorld(() -> m.landmarks.job(m.world(world), List.of(player), List.of(eye)));
        runJob("landmarks", job);
        String place = halsmapper.hytale.bridge.KnowItAllBridge.placeSubject(l.locale), ours = halsmapper.hytale.bridge.KnowItAllBridge.subject(l.id);
        boolean seen;
        synchronized (m.lock) {
            seen = m.landmarks.book(world).hasSeen(player, l.id);
        }
        expect(seen, l.id + " wasn't seen from " + eye);
        // KnowItAll answers on a world's thread only (its notes are per world).
        boolean onPlace = onWorld(() -> halsmapper.hytale.bridge.KnowItAllBridge.hasEntry(player, place));
        boolean onOurs = onWorld(() -> halsmapper.hytale.bridge.KnowItAllBridge.hasEntry(player, ours));
        expect(onPlace && !onOurs, "entries: place " + onPlace + ", ours " + onOurs);
        return l.prefab + " at " + l.pos + " is " + place + "; seen: one entry, the place's";
    }

    /** Contract 5c through the API: everything near the centre, each parent an index into the same answer. */
    private String placements(Places p) throws Exception {
        expect(p.capabilities().placements(), "capabilities().placements is false");
        PollResult r = await(p, p.placementsNear(apiPos(centre), 64));
        expect(r.status() == PollStatus.OK, r.status() + " " + r.reason() + " " + r.field());
        List<hledjolf.halsmapper.api.PlacementResult> l = r.placements();
        int children = 0, located = 0;
        for (hledjolf.halsmapper.api.PlacementResult e : l) {
            if (e.parent() != null) {
                children++;
                expect(e.parent() >= 0 && e.parent() < l.size(), "parent " + e.parent() + " outside the answer of " + l.size());
            }
            if (e.locale() != null) located++;
        }
        PollResult c = await(p, p.placements(world, centre.x >> 5, centre.z >> 5));
        expect(c.status() == PollStatus.OK || c.status() == PollStatus.NONE, "chunk: " + c.status() + " " + c.reason());
        PollResult far = p.poll(p.placementsNear(apiPos(centre), 300));
        expect(far.status() == PollStatus.FAILED && "radius".equals(far.field()), "radius 300: " + far.status());
        return l.size() + " within 64 (" + children + " with a parent, " + located + " with a locale); the centre's chunk "
            + (c.status() == PollStatus.OK ? c.placements().size() : 0) + "; radius 300 refused";
    }

    private String landmarks() throws Exception {
        halsmapper.core.landmarks.LandmarkJob job = onWorld(() -> m.landmarks.job(m.world(world), List.of("selftest-player"), List.of(centre.offset(0, 1, 0))));
        runJob("landmarks", job);
        String out = onWorld(() -> {
            synchronized (m.lock) {
                halsmapper.core.landmarks.LandmarkBook b = m.landmarks.book(world);
                StringBuilder s = new StringBuilder(b.all().size() + " landmarks: ");
                int n = 0;
                for (halsmapper.core.landmarks.Landmark l : b.near(centre, 2048, 2)) {
                    if (n++ == 5) break;
                    s.append(halsmapper.core.landmarks.LandmarkBook.words(l.name(), m.lang)).append(" (").append(l.level).append(", ")
                        .append((int) Math.sqrt((double) l.pos.dist2(centre))).append(" m)").append(b.hasSeen("selftest-player", l.id) ? " seen" : "").append("; ");
                }
                expect(!b.all().isEmpty(), "no landmark around the centre");
                return s.toString();
            }
        });
        java.util.Set<String> types = new java.util.TreeSet<>();
        for (var t : hledjolf.events.api.Events.lookup().types()) types.add(t.type());
        expect(types.contains("halsmapper.described") && types.contains("halsmapper.landmark_seen"), "event types " + types);
        expect(halsmapper.hytale.bridge.EventsBridge.refusals == 0, "CommandDeck refused " + halsmapper.hytale.bridge.EventsBridge.refusals + " of the conditions");
        return out + "events registered";
    }

    private halsmapper.core.places.Answer askSpawners() {
        synchronized (m.lock) {
            halsmapper.core.places.ModPlaces mod = m.places.bind("Hledjolf:HalsMapperSelfTest");
            Map<String, Object> q = new LinkedHashMap<>();
            q.put("kind", "spawner");
            q.put("what", new ArrayList<Object>(List.of("Trork", "Goblin", "Outlander", "Skeleton", "Zombie")));
            q.put("radius", 32L);
            q.put("limit", 8L);
            String h = mod.findNearest(halsmapper.core.markers.WorldPos.of(world, centre).toJson(), q);
            for (Stepper s : m.places.drainJobs()) halsmapper.core.work.Slices.runToEnd(s);
            return mod.poll(h);
        }
    }

    private String sites(Places p, String kind, int radius) throws Exception {
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("kind", kind);
        q.put("radius", radius);
        q.put("limit", 3);
        PollResult r = await(p, p.findSites(apiPos(centre), q));
        expect(r.status() == PollStatus.OK || r.status() == PollStatus.NONE, r.status() + " " + r.reason() + " " + r.field());
        if (r.status() == PollStatus.NONE) return "none within " + radius;
        StringBuilder b = new StringBuilder();
        for (SiteResult s : r.sites()) {
            if (someSite == null) someSite = s.site();
            b.append(s.kind()).append(" ").append(s.distance()).append("m depth ").append(s.depth()).append("; ");
        }
        return b.toString();
    }

    private String prefabs(Places p) throws Exception {
        SignatureSet sigs = m.signatures();
        expect(sigs != null, "signatures not ready");
        TreeSet<String> tops = new TreeSet<>();
        for (Signature s : sigs.all()) {
            int slash = s.prefab.indexOf('/');
            tops.add(slash < 0 ? s.prefab : s.prefab.substring(0, slash));
        }
        PollResult r = await(p, p.findPrefabs(apiPos(centre), new PrefabQuery(new ArrayList<>(tops), 96, 5, 85)));
        expect(r.status() == PollStatus.OK || r.status() == PollStatus.NONE, r.status() + " " + r.reason() + " " + r.field());
        if (r.status() == PollStatus.NONE) return "none within 96 (searched " + tops.size() + " top folders)";
        StringBuilder b = new StringBuilder();
        for (PrefabResult f : r.prefabs()) b.append(f.family()).append(" ").append(f.match()).append("% x").append(f.pieces()).append("; ");
        return b.toString();
    }

    /** A 1x2x8 tunnel dug below the ground near the centre, and a hollow 3x3x3 plank box on the ground beside it. */
    private String edit() throws Exception {
        return onWorld(() -> {
            ChunkStore cs = w.getChunkStore();
            String planksKey = null;
            var map = BlockType.getAssetMap();
            for (int i = 0; i < map.getNextIndex() && planksKey == null; i++) {
                BlockType t = map.getAsset(i);
                if (t != null && t.getId().endsWith("_Planks") && String.valueOf(t.getMaterial()).equals("Solid")) planksKey = t.getId();
            }
            if (planksKey == null) throw new AssertionError("no planks block");
            BlockType planks = BlockType.fromString(planksKey), air = BlockType.fromString(BlockType.EMPTY_KEY);
            int planksId = map.getIndex(planksKey), airId = map.getIndex(BlockType.EMPTY_KEY);
            int edited = 0;
            int[] at = solidRun();
            int ty = at[0], tz = at[1];
            for (int x = 4; x < 12; x++)
                for (int y = ty; y < ty + 2; y++) edited += set(cs, x, y, tz, airId, air);
            if (edited != 16) throw new AssertionError("dug " + edited + " of the tunnel's 16 cells at y " + ty + ", z " + tz);
            int by = ground(22, 22) + 1;
            for (int x = 21; x <= 23; x++)
                for (int z = 21; z <= 23; z++)
                    for (int y = by; y <= by + 2; y++) {
                        boolean shell = x == 21 || x == 23 || z == 21 || z == 23 || y == by || y == by + 2;
                        if (shell) edited += set(cs, x, y, z, planksId, planks);
                    }
            return edited + " cells set (tunnel y " + ty + ", z " + tz + ", box on y " + by + ", " + planksKey + ")";
        });
    }

    /**
     * Where the scripted tunnel goes, as {y, z}: x 4 to 11, two high, every cell rock or soil, so the dig is a tunnel's
     * and not the rim of a cave that was there already. The nearest to 6 below the ground first, then deeper, then
     * rows beside it.
     */
    private int[] solidRun() {
        WorldState ws;
        synchronized (m.lock) {
            ws = m.world(world);
        }
        halsmapper.core.world.WorldView v = new halsmapper.core.world.WorldView(ws.chunks);
        for (int z = 16; z >= 4; z -= 2) {
            int top = ground(4, z) - 6;
            for (int y = top; y > top - 30; y--) {
                boolean solid = true;
                for (int x = 4; x < 12 && solid; x++)
                    for (int h = y; h < y + 2 && solid; h++) {
                        halsmapper.core.blocks.BlockInfo b = v.info(x, h, z);
                        solid = b != null && halsmapper.core.world.Heightmap.isTerrain(b);
                    }
                if (solid) return new int[] {y, z};
            }
        }
        throw new AssertionError("no solid ground for the scripted tunnel near the centre");
    }

    private static int set(ChunkStore cs, int x, int y, int z, int id, BlockType t) {
        Ref<ChunkStore> sec = cs.getChunkSectionReferenceAtBlock(x, y, z);
        if (sec == null) return 0;
        return BlockOperations.setBlock(cs, sec, x, y, z, id, t, 0, 0, 0) ? 1 : 0;
    }
}
