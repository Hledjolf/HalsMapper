package halsmapper.hytale;

import com.hypixel.hytale.server.core.HytaleServer;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import halsmapper.core.geom.Pos;
import halsmapper.core.json.Json;
import halsmapper.core.placements.Placement;
import halsmapper.core.placements.PlacementStore;
import halsmapper.hytale.world.FileStore;
import halsmapper.hytale.world.PlacementTrace;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Reading the generator (V1.1 §2.9.11): per world, which prefabs it placed, asked around spawn when the world opens,
 * around each player as they enter new chunks, and on demand ahead of both; two chunks at a time, on the generator's own
 * threads, never the world's. Kept in the world's {@code placements.txt.gz} under a key (seed, game version, generator
 * data), so ground is asked about once.
 */
public final class Generator implements halsmapper.hytale.places.PlacesBridge.PlacementSource {
    static final String FILE = "placements.txt.gz";
    /** The furthest one question reaches, in blocks (contract §5c). */
    public static final int FURTHEST = 256;
    private static final int SHIFT = 5;

    /** Operator settings, {@code generator.json} in the plugin's folder (§2.9.11 c). */
    static final class Config {
        boolean enabled = true;
        int spawnChunks = 16;
        int playerChunks = 8;
        int atOnce = 2;
        /** The background waits this long after a world opens: the server's own start is its busiest time. */
        int startDelaySeconds = 60;
        /** No chunk is started while more of the heap than this is in use (percent). */
        int heapPercent = 70;
    }

    /** The world is marked failed after this many chunks in a row couldn't be asked (§2.9.11 g). */
    static final int FAILURES_IN_A_ROW = 5;

    private final Mapper m;
    final Config config = new Config();
    private final Map<String, Ground> grounds = new ConcurrentHashMap<>();
    /** World names the reader can't run in, with why (logged once). */
    private final Map<String, String> cannot = new ConcurrentHashMap<>();
    private final Map<String, String> last = new ConcurrentHashMap<>();
    /** Told each chunk's placements as kept, on the generator's threads. */
    private final List<BiConsumer<String, List<Placement>>> listeners = new CopyOnWriteArrayList<>();

    Generator(Mapper m) {
        this.m = m;
    }

    void configure(Path folder) {
        Path f = folder == null ? null : folder.resolve("generator.json");
        if (f == null || !Files.exists(f)) return;
        try {
            Map<String, Object> o = Json.parseObject(Files.readString(f, StandardCharsets.UTF_8));
            config.enabled = Json.bool(o, "enabled", true);
            config.spawnChunks = (int) Math.max(0, Math.min(64, Json.num(o, "spawnChunks", 16)));
            config.playerChunks = (int) Math.max(0, Math.min(32, Json.num(o, "playerChunks", 8)));
            config.atOnce = (int) Math.max(1, Math.min(8, Json.num(o, "atOnce", 2)));
            config.startDelaySeconds = (int) Math.max(0, Math.min(3600, Json.num(o, "startDelaySeconds", 60)));
            config.heapPercent = (int) Math.max(30, Math.min(95, Json.num(o, "heapPercent", 70)));
            // What's scenery (§2.9.11 f): patterns on the prefab's name, replacing the defaults when given.
            Object sc = o.get("scenery");
            if (sc instanceof List<?>) {
                List<String> l = new ArrayList<>();
                for (Object x : (List<?>) sc) if (x instanceof String && !((String) x).isBlank()) l.add(((String) x).trim());
                Placement.scenery(l);
            } else if (sc != null) {
                m.warn("generator.json: scenery must be a list of prefab name patterns; using the defaults");
            }
            // What's laid in touching pieces, one group (§2.9.11 f): patterns, replacing the defaults when given.
            Object gr = o.get("groups");
            if (gr instanceof List<?>) {
                List<String> l = new ArrayList<>();
                for (Object x : (List<?>) gr) if (x instanceof String && !((String) x).isBlank()) l.add(((String) x).trim());
                Placement.groups(l);
            } else if (gr != null) {
                m.warn("generator.json: groups must be a list of prefab name patterns; using the defaults");
            }
        } catch (IOException | RuntimeException e) {
            m.warn("generator.json couldn't be read (" + e.getMessage() + "); using the defaults");
        }
    }

    public void listen(BiConsumer<String, List<Placement>> l) {
        listeners.add(l);
    }

    /** One world's questions and answers. */
    final class Ground {
        final World world;
        final String name;
        final PlacementTrace trace;
        final PlacementStore store;
        final ArrayDeque<long[]> urgent = new ArrayDeque<>();
        final ArrayDeque<long[]> waiting = new ArrayDeque<>();
        final java.util.Set<Long> queued = new java.util.HashSet<>();
        final List<Waiter> waiters = new ArrayList<>();
        int busy;
        final long startAfter = System.nanoTime() + config.startDelaySeconds * 1_000_000_000L;
        long heldBack;
        int inARow;
        int failures;
        String lastFailure;
        /** Chunks that threw once and were put back. */
        final java.util.Set<Long> retried = new java.util.HashSet<>();
        volatile boolean failed;
        volatile boolean closed;
        volatile int savedAt = -1;
        long spawnStarted;
        int spawnLeft = -1;
        volatile String spawnTook;
        volatile long nanos;
        volatile int answered;

        Ground(World world, PlacementTrace trace, PlacementStore store) {
            this.world = world;
            this.name = world.getName();
            this.trace = trace;
            this.store = store;
        }

        /** Nearest first, after what's already waiting; {@code first} goes ahead of the background. */
        void ask(List<int[]> chunks, boolean first) {
            synchronized (this) {
                List<long[]> add = new ArrayList<>();
                for (int[] c : chunks) {
                    long k = PlacementStore.pack(c[0], c[1]);
                    if (store.asked(c[0], c[1])) continue;
                    if (queued.add(k)) add.add(new long[] {c[0], c[1]});
                    else if (first) {
                        for (Iterator<long[]> it = waiting.iterator(); it.hasNext(); ) {
                            long[] w = it.next();
                            if (w[0] == c[0] && w[1] == c[1]) {
                                it.remove();
                                add.add(w);
                            }
                        }
                    }
                }
                (first ? urgent : waiting).addAll(add);
            }
            next();
        }

        void around(int cx, int cz, int radius) {
            List<int[]> ring = new ArrayList<>();
            for (int r = 0; r <= radius; r++) for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++)
                if (Math.max(Math.abs(dx), Math.abs(dz)) == r) ring.add(new int[] {cx + dx, cz + dz});
            ask(ring, false);
        }

        void next() {
            while (true) {
                long[] c;
                synchronized (this) {
                    if (closed || failed || busy >= config.atOnce) return;
                    if (urgent.isEmpty() && (waiting.isEmpty() || System.nanoTime() < startAfter)) return;
                    if (!roomy()) {
                        heldBack++;
                        return;
                    }
                    c = urgent.poll();
                    if (c == null) c = waiting.poll();
                    if (c == null) return;
                    busy++;
                }
                int cx = (int) c[0], cz = (int) c[1];
                long t0 = System.nanoTime();
                CompletableFuture<List<Placement>> f;
                try {
                    f = trace.ask(cx, cz);
                } catch (RuntimeException e) {
                    f = CompletableFuture.failedFuture(e);
                }
                f.whenComplete((found, wrong) -> {
                    if (wrong == null && !closed) try {
                        List<Placement> kept = store.answer(cx, cz, found);
                        for (Placement p : kept) derive(p);
                        nanos += System.nanoTime() - t0;
                        answered++;
                        for (BiConsumer<String, List<Placement>> l : listeners) l.accept(name, kept);
                    } catch (RuntimeException e) {
                        wrong = e;
                    }
                    boolean first = false;
                    String why = null;
                    synchronized (this) {
                        busy--;
                        queued.remove(PlacementStore.pack(cx, cz));
                        if (wrong == null) inARow = 0;
                        else if (!closed) {
                            failures++;
                            why = causes(wrong);
                            if (lastFailure == null) m.warn("generator: " + name + ": chunk " + cx + " " + cz + " couldn't be asked: " + why);
                            lastFailure = why;
                            long k = PlacementStore.pack(cx, cz);
                            if (++inARow >= FAILURES_IN_A_ROW) {
                                first = !failed;
                                failed = true;
                            } else if (retried.add(k) && queued.add(k)) {
                                waiting.add(new long[] {cx, cz});
                            }
                        }
                        if (spawnLeft > 0 && --spawnLeft == 0) spawnTook = String.format("%.1f s", (System.nanoTime() - spawnStarted) / 1e9);
                    }
                    if (first) m.warn("generator: " + name + ": " + FAILURES_IN_A_ROW + " chunks in a row couldn't be asked (" + why + "); placements here are unknown until a restart");
                    if (spawnTook != null && spawnLeft == 0) {
                        spawnLeft = -1;
                        m.places.log.accept("generator: " + name + ": the spawn area, " + store.chunksAsked() + " chunks and " + store.size() + " placements, in " + spawnTook);
                    }
                    settle();
                    next();
                });
            }
        }

        /** Completes every question whose chunks have all been asked, or that can't be answered now. */
        void settle() {
            List<Waiter> done = new ArrayList<>();
            synchronized (this) {
                for (Iterator<Waiter> it = waiters.iterator(); it.hasNext(); ) {
                    Waiter w = it.next();
                    if (failed || closed || w.ready(store)) {
                        it.remove();
                        done.add(w);
                    }
                }
            }
            for (Waiter w : done) {
                if (failed || closed) w.future.complete(null);
                else w.future.complete(w.answer.get());
            }
        }

        /** {@code column_shifts} and {@code underground}, worked out once, off the world's thread. */
        void derive(Placement p) {
            if (Placement.scenery(p.prefab)) return;
            if (p.columnShifts == null) p.columnShifts = trace.columnShifts(p);
            if (p.underground == null) p.underground = trace.underground(p);
        }
    }

    /** A question waiting for its chunks. */
    private static final class Waiter {
        final List<int[]> chunks;
        final java.util.function.Supplier<List<Placement>> answer;
        final CompletableFuture<List<Placement>> future = new CompletableFuture<>();

        Waiter(List<int[]> chunks, java.util.function.Supplier<List<Placement>> answer) {
            this.chunks = chunks;
            this.answer = answer;
        }

        boolean ready(PlacementStore s) {
            for (int[] c : chunks) if (!s.asked(c[0], c[1])) return false;
            return true;
        }
    }

    // ------------------------------------------------------------------ opening, players, closing

    /** The world's reader, opened on first use; null where it can't run. */
    Ground ground(World w) {
        if (w == null || !config.enabled) return null;
        Ground g = grounds.get(w.getName());
        if (g != null || cannot.containsKey(w.getName())) return g;
        synchronized (this) {
            g = grounds.get(w.getName());
            if (g != null) return g;
            PlacementTrace trace;
            try {
                trace = PlacementTrace.of(w);
            } catch (RuntimeException | LinkageError e) {
                trace = null;
                cannot.put(w.getName(), "the generator can't be wrapped (" + e + ")");
            }
            if (trace == null) {
                cannot.putIfAbsent(w.getName(), "the world's generator isn't the older one");
                m.places.log.accept("generator: " + w.getName() + ": " + cannot.get(w.getName()) + "; its placements are unknown");
                return null;
            }
            String key = key(trace, w);
            PlacementStore store = PlacementStore.read(key, SHIFT, read(w.getName()));
            g = new Ground(w, trace, store);
            g.savedAt = store.changes();
            grounds.put(w.getName(), g);
            Ground ground = g;
            trace.spawn().whenComplete((at, wrong) -> {
                if (at == null) return;
                List<int[]> ring = new ArrayList<>();
                int r = config.spawnChunks;
                for (int d = 0; d <= r; d++) for (int dx = -d; dx <= d; dx++) for (int dz = -d; dz <= d; dz++)
                    if (Math.max(Math.abs(dx), Math.abs(dz)) == d && !store.asked((at[0] >> SHIFT) + dx, (at[1] >> SHIFT) + dz))
                        ring.add(new int[] {(at[0] >> SHIFT) + dx, (at[1] >> SHIFT) + dz});
                synchronized (ground) {
                    ground.spawnStarted = Math.max(System.nanoTime(), ground.startAfter);
                    ground.spawnLeft = ring.isEmpty() ? -1 : ring.size();
                }
                ground.ask(ring, false);
            });
            return g;
        }
    }

    /** Under the heap limit. The store is small (about 16 MB for the spawn area); asking briefly needs more. */
    private boolean roomy() {
        Runtime rt = Runtime.getRuntime();
        return heapInUse() * 100 < rt.maxMemory() * config.heapPercent;
    }

    /**
     * The heap in use after the last garbage collection: what's really held. Counting the heap as it stands held the
     * reader back for good on a busy server, where much of it is garbage not yet collected (2026-12-06: 204 holds and
     * 147 s for the spawn area, against 19 ms a chunk).
     */
    static long heapInUse() {
        java.util.Set<String> heap = new java.util.HashSet<>();
        for (java.lang.management.MemoryPoolMXBean p : java.lang.management.ManagementFactory.getMemoryPoolMXBeans()) {
            if (p.getType() == java.lang.management.MemoryType.HEAP) heap.add(p.getName());
        }
        long end = -1, after = -1;
        try {
            for (java.lang.management.GarbageCollectorMXBean b : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
                if (!(b instanceof com.sun.management.GarbageCollectorMXBean)) continue;
                com.sun.management.GcInfo i = ((com.sun.management.GarbageCollectorMXBean) b).getLastGcInfo();
                if (i == null || i.getEndTime() <= end) continue;
                long used = 0;
                for (Map.Entry<String, java.lang.management.MemoryUsage> e : i.getMemoryUsageAfterGc().entrySet()) {
                    if (heap.contains(e.getKey())) used += e.getValue().getUsed();
                }
                end = i.getEndTime();
                after = used;
            }
        } catch (RuntimeException | LinkageError e) {
            after = -1;
        }
        return after >= 0 ? after : heapNow();
    }

    /** Before any collection: every heap pool but eden, whose garbage is cleared all the time. */
    static long heapNow() {
        long used = 0;
        boolean any = false;
        for (java.lang.management.MemoryPoolMXBean p : java.lang.management.ManagementFactory.getMemoryPoolMXBeans()) {
            if (p.getType() != java.lang.management.MemoryType.HEAP || p.getName().contains("Eden")) continue;
            used += p.getUsage().getUsed();
            any = true;
        }
        Runtime rt = Runtime.getRuntime();
        return any ? used : rt.totalMemory() - rt.freeMemory();
    }

    /** An error and its causes, one after another. */
    static String causes(Throwable t) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; t != null && i < 6; i++, t = t.getCause()) {
            if (t instanceof java.util.concurrent.CompletionException && t.getCause() != null) continue;
            b.append(b.length() == 0 ? "" : " < ").append(t);
            StackTraceElement[] st = t.getStackTrace();
            if (t.getCause() == null && st.length > 0) b.append(" at ").append(st[0]);
        }
        return b.toString();
    }

    private static String key(PlacementTrace t, World w) {
        Package game = HytaleServer.class.getPackage();
        String v = game == null ? null : game.getImplementationVersion();
        return Integer.toHexString((t.seed() + "|" + v + "|" + t.data()).hashCode());
    }

    /** From the heartbeat: opens every world, and asks around each player who has gone into another chunk. */
    void tick() {
        if (!config.enabled || Universe.get() == null) return;
        for (World w : Universe.get().getWorlds().values()) {
            Ground g = ground(w);
            if (g == null) continue;
            g.next();
            for (PlayerRef p : w.getPlayerRefs()) {
                if (!p.isValid() || p.getTransform() == null) continue;
                int cx = (int) Math.floor(p.getTransform().getPosition().x) >> SHIFT, cz = (int) Math.floor(p.getTransform().getPosition().z) >> SHIFT;
                String here = w.getName() + " " + cx + " " + cz;
                if (!here.equals(last.put(p.getUuid().toString(), here))) g.around(cx, cz, config.playerChunks);
            }
            Pos walker = m.standIn(w);
            if (walker != null) g.around(walker.x >> SHIFT, walker.z >> SHIFT, config.playerChunks);
        }
    }

    /** The world is closing: what's to be written goes into the batch. */
    void close(String world, FileStore.Batch b) {
        Ground g = grounds.get(world);
        if (g == null) return;
        save(g, b);
        grounds.remove(world);
        g.closed = true;
        g.settle();
    }

    // ------------------------------------------------------------------ questions

    /** Null when the world's generator can't be asked (§2.9.11 g). */
    PlacementStore store(String world) {
        Ground g = ground(world);
        return g == null || g.failed ? null : g.store;
    }

    private Ground ground(String world) {
        return world == null || Universe.get() == null ? null : ground(Universe.get().getWorld(world));
    }

    /** Whether the operator has reading the generator switched on (contract §5c's capability). */
    @Override
    public boolean reading() {
        return config.enabled;
    }

    /** Why a world's placements are unknown, or null when they can be asked. */
    public String cannot(String world) {
        Ground g = ground(world);
        if (g != null) return g.failed ? "the generator failed here; placements are unknown until a restart" : null;
        if (!config.enabled) return "reading the generator is switched off (generator.json)";
        String why = cannot.get(world);
        return why != null ? why : "no world " + world;
    }

    /**
     * Every placement within {@code radius} of a position, and their parents; asks for any chunk not yet asked, ahead of
     * the background. Completes with null when it can't be answered.
     */
    public CompletableFuture<List<Placement>> near(String world, Pos at, int radius) {
        Ground g = ground(world);
        if (g == null || g.failed) return CompletableFuture.completedFuture(null);
        int r = Math.max(0, Math.min(FURTHEST, radius));
        return wait(g, g.store.missing(at.x, at.z, r), () -> g.store.near(at, r));
    }

    /**
     * A chunk's placements as prefab hits, for the describer, landmarks and {@code findPrefabs} (§2.9.11 e): those whose
     * origin is in the chunk, scenery left out, recorded (tier 2, so no 60% rule), with the integrity as the match where it
     * has been measured. Null when the chunk hasn't been asked (it's queued now, and block matching answers meanwhile) or
     * the reader can't run here.
     */
    public List<halsmapper.core.prefab.PrefabHit> hits(String world, int cx, int cz) {
        return hits(world, cx, cz, false);
    }

    /** The same; with {@code outermost}, only whole places (a village, not its houses): for landmarks (hm-1-1 s1.2). */
    public List<halsmapper.core.prefab.PrefabHit> hits(String world, int cx, int cz, boolean outermost) {
        // Not opened here: that reads the world's file, and jobs ask this under the lock. The heartbeat opens it.
        Ground g = grounds.get(world);
        if (g == null || g.failed) return null;
        if (!g.store.asked(cx, cz)) {
            g.ask(List.of(new int[] {cx, cz}), false);
            return null;
        }
        List<halsmapper.core.prefab.PrefabHit> out = new ArrayList<>();
        for (Placement p : g.store.in(cx, cz)) {
            if (Placement.scenery(p.prefab) || (outermost && p.parent != null) || (p.origin.x >> SHIFT) != cx || (p.origin.z >> SHIFT) != cz) continue;
            Double i = p.integrity;
            halsmapper.core.prefab.PrefabHit h = new halsmapper.core.prefab.PrefabHit(p.prefab, halsmapper.core.prefab.Families.familyOf(p.prefab),
                p.origin, p.yaw, false, i == null ? 100 : (int) Math.round(i * 100), p.bounds, RECORDED);
            // Surface and underground landmarks never compete (§2.9.7, HM-085).
            h.underground = p.underground;
            out.add(h);
        }
        return out;
    }

    /** {@link halsmapper.core.prefab.PrefabHit#tier} for a placement the generator recorded. */
    static final int RECORDED = 2;

    /** What has any part in a chunk; asks for it first if needed. Null when it can't be answered. */
    public CompletableFuture<List<Placement>> in(String world, int cx, int cz) {
        Ground g = ground(world);
        if (g == null || g.failed) return CompletableFuture.completedFuture(null);
        List<int[]> need = g.store.asked(cx, cz) ? List.of() : List.of(new int[] {cx, cz});
        return wait(g, need, () -> g.store.in(cx, cz));
    }

    private CompletableFuture<List<Placement>> wait(Ground g, List<int[]> need, java.util.function.Supplier<List<Placement>> answer) {
        if (need.isEmpty()) return CompletableFuture.completedFuture(answer.get());
        Waiter w = new Waiter(need, answer);
        synchronized (g) {
            g.waiters.add(w);
        }
        g.ask(need, true);
        g.settle();
        return w.future;
    }

    /** Coverage for Proscenium: TRUE when the chunk and the 8 around it were asked, FALSE when not, null where it can't run. */
    public Boolean covered(String world, int x, int z) {
        Ground g = grounds.get(world);
        if (g == null) return cannot.containsKey(world) || !config.enabled ? null : Boolean.FALSE;
        return g.failed ? null : g.store.covered(x, z);
    }

    /** Integrity at the anchor, measured on the world's thread when all its ground is in memory; null when not yet. */
    public Double integrity(String world, Placement p) {
        Ground g = grounds.get(world);
        // Only on that world's thread: its store refuses reads from another (CD-271). Null is "not yet".
        if (g == null || !g.world.isInThread()) return null;
        Double v = g.trace.integrity(g.world, p);
        if (v != null) p.integrity = v;
        return v;
    }

    /** The generator's ground height at a column; null where the reader can't run. */
    public Integer groundHeight(String world, int x, int z) {
        Ground g = grounds.get(world);
        return g == null || g.failed ? null : g.trace.ground(x, z);
    }

    /** The members of a top piece's group (§2.9.11 f), itself included; empty when it has none. */
    public List<Placement> group(String world, Placement p) {
        Ground g = grounds.get(world);
        return g == null ? List.of() : g.store.group(p);
    }

    /** Top pieces whose group changed since last asked. */
    public List<Placement> regrouped(String world) {
        Ground g = grounds.get(world);
        return g == null ? List.of() : g.store.regrouped();
    }

    /** Every placement kept for a world; empty when none. */
    public java.util.Collection<Placement> kept(String world) {
        Ground g = grounds.get(world);
        return g == null ? List.of() : g.store.all();
    }

    /** Non-scenery placements by prefab, for those {@code named} doesn't hold. */
    public Map<String, Integer> unnamed(String world, java.util.Set<String> named) {
        Ground g = grounds.get(world);
        return g == null ? Map.of() : g.store.unnamedCounts(named);
    }

    /** Counts up each time the world's store changes; -1 for a world not being read. */
    public int storeChanges(String world) {
        Ground g = grounds.get(world);
        return g == null ? -1 : g.store.changes();
    }

    /** The worlds being read. */
    public List<String> worlds() {
        return new ArrayList<>(grounds.keySet());
    }

    /** For {@code /hm generator status}: one line a world. */
    public List<String> status() {
        List<String> out = new ArrayList<>();
        out.add("generator: " + (config.enabled ? "on" : "off") + ", " + config.spawnChunks + " chunks around spawn, " + config.playerChunks
            + " around players, " + config.atOnce + " at a time, after " + config.startDelaySeconds + " s, under " + config.heapPercent + "% of the heap");
        for (Ground g : grounds.values()) {
            int waiting;
            synchronized (g) {
                waiting = g.urgent.size() + g.waiting.size() + g.busy;
            }
            double ms = g.answered == 0 ? 0 : g.nanos / 1e6 / g.answered;
            out.add(g.name + ": " + g.store.chunksAsked() + " chunks asked, " + g.store.size() + " placements, " + waiting + " waiting, key " + g.store.key()
                + (g.spawnTook != null ? ", spawn area in " + g.spawnTook : "") + String.format(", %.0f ms a chunk", ms)
                + (g.store.parentDiffers() > 0 ? ", " + g.store.parentDiffers() + " children with another parent from another chunk" : "")
                + (g.heldBack > 0 ? ", held back " + g.heldBack + " times for memory" : "") + (g.failures > 0 ? ", " + g.failures + " chunks threw (last: " + g.lastFailure + ")" : "") + (g.failed ? ", FAILED" : ""));
        }
        for (Map.Entry<String, String> e : cannot.entrySet()) out.add(e.getKey() + ": " + e.getValue());
        return out;
    }

    // ------------------------------------------------------------------ saving

    private String read(String world) {
        Path f = m.worldFolder(world);
        byte[] b = f == null ? null : m.files.readBytes(f.resolve(FILE));
        if (b == null) return null;
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(b))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            m.warn("generator: " + world + "'s " + FILE + " couldn't be read (" + e.getMessage() + "); its ground is asked about again");
            return null;
        }
    }

    /** Each world whose store changed since it was last saved. */
    void save(FileStore.Batch b) {
        for (Ground g : grounds.values()) save(g, b);
    }

    /** The store's text is made and packed when the batch is written, away from every lock. */
    private void save(Ground g, FileStore.Batch b) {
        if (g.store.changes() == g.savedAt) return;
        Path f = m.worldFolder(g.name);
        if (f == null) return;
        b.add(f.resolve(FILE), () -> {
            int now = g.store.changes();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (GZIPOutputStream z = new GZIPOutputStream(out)) {
                z.write(g.store.write().getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            g.savedAt = now;
            return out.toByteArray();
        });
    }
}
