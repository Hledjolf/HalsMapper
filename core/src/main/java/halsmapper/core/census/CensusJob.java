package halsmapper.core.census;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;
import halsmapper.core.json.Json;
import halsmapper.core.prefab.Families;
import halsmapper.core.prefab.MatchJob;
import halsmapper.core.prefab.PrefabHit;
import halsmapper.core.prefab.SignatureSet;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The world census (V1.1 §2.9.8): one JSON line a chunk, over a square of chunks, row by row. The adapter gets each chunk
 * ready ({@link Source}), a few ahead so waiting costs nothing; the counting and the prefab matching run on workers.
 *
 * <p>A line is written once the rows after it that a prefab can reach back from are done ({@link #HOLD}), so that a
 * chest's prefab is known even when the prefab belongs to a later chunk.
 */
public final class CensusJob implements Stepper {
    public enum State { PENDING, READY, ABSENT }

    /** Port: the world's chunks, awake, and what only the game can say about them. On the world's thread. */
    public interface Source {
        /** Starts getting a chunk and the ones around it ready, or says how it's going. Asked again until it isn't PENDING. */
        State prepare(int cx, int cz);

        /** Zone, biome, caves and so on from the generator, as census fields; null while it's still being asked. */
        Map<String, Object> generated(int cx, int cz);

        /**
         * What's alive in a READY chunk: {@code containers} (a list of maps with a {@code pos} list) and any other fields.
         * {@code cells}: where container blocks are.
         */
        Map<String, Object> live(int cx, int cz, List<Pos> cells);

        /** The chunk is done with. */
        void release(int cx, int cz);
    }

    /** Port: where the lines go, in order. */
    public interface Sink {
        void line(String json);
    }

    /** Chunks asked for ahead of the one being counted. */
    public static final int AHEAD = 12;
    /** Rows a line waits for: prefabs reach at most this many chunks back from their first anchor. */
    public static final int HOLD = 2;
    /** A prefab known by its blocks counts from this match; the matcher reports plenty below it that aren't there. */
    public static final int MATCH = 60;

    private static final class Line {
        final int cz;
        final Map<String, Object> fields;

        Line(int cz, Map<String, Object> fields) {
            this.cz = cz;
            this.fields = fields;
        }
    }

    private final ChunkSource world;
    private final Source source;
    private final SignatureSet signatures;
    private final Families families;
    private final Sink sink;
    private final int cx0, cz0, width;
    private final int total;

    private int next;
    private int asked;
    private int stage;
    private WorldView view;
    private int[][] columns;
    private int col, sec;
    private ChunkCensus counted;
    private MatchJob matching;
    private Supplier<Object> comp;

    private final List<PrefabHit> hits = new ArrayList<>();
    private final List<Line> held = new ArrayList<>();
    private int done, absent;
    private volatile boolean stop;

    /** Chunks {@code cx0 .. cx0+width-1} by {@code cz0 .. cz0+width-1}. {@code signatures} may be null: no prefabs then. */
    public CensusJob(ChunkSource world, Source source, SignatureSet signatures, Families families, Sink sink, int cx0, int cz0, int width) {
        this.world = world;
        this.source = source;
        this.signatures = signatures;
        this.families = families;
        this.sink = sink;
        this.cx0 = cx0;
        this.cz0 = cz0;
        this.width = width;
        this.total = width * width;
    }

    public int total() {
        return total;
    }

    /** Chunks counted so far. */
    public int done() {
        return done;
    }

    /** Chunks passed over because they've never been generated. */
    public int absent() {
        return absent;
    }

    /** Ends it after the chunk it's on; what's counted is written. */
    public void stop() {
        stop = true;
    }

    @Override
    public Supplier<Object> computation() {
        if (stage == 2) {
            Supplier<Object> c = comp;
            comp = null;
            return c;
        }
        return matching == null ? null : matching.computation();
    }

    private int x(int i) {
        return cx0 + i % width;
    }

    private int z(int i) {
        return cz0 + i / width;
    }

    @Override
    public Status step(Slice slice) {
        while (true) {
            slice.progress(next, total);
            Status s = grain(slice);
            if (s != null) return s;
            if (slice.expired()) return Status.CONTINUE;
        }
    }

    private Status grain(Slice slice) {
        if (next >= total || (stop && stage == 0)) {
            for (int i = next; i < asked; i++) source.release(x(i), z(i));
            asked = next;
            flush(Integer.MAX_VALUE);
            return Status.DONE;
        }
        int cx = x(next), cz = z(next);
        switch (stage) {
            case 0: {
                while (asked < Math.min(total, next + AHEAD)) {
                    source.prepare(x(asked), z(asked));
                    asked++;
                }
                // Keeps the ones ahead going too.
                for (int i = next + 1; i < asked; i++) source.prepare(x(i), z(i));
                State st = source.prepare(cx, cz);
                if (st == State.PENDING) return Status.CONTINUE;
                if (st == State.ABSENT) {
                    absent++;
                    end(cx, cz);
                    return null;
                }
                view = new WorldView(world);
                view.reuseBuffers(true);
                columns = ChunkCensus.neighbours(cx, cz);
                col = 0;
                sec = world.minSection();
                stage = 1;
                return null;
            }
            case 1: {
                // One section a grain: the chunk's column and the four beside it.
                if (col < columns.length) {
                    view.section(columns[col][0], sec, columns[col][1]);
                    if (++sec > world.maxSection()) {
                        sec = world.minSection();
                        col++;
                    }
                    return null;
                }
                if (!slice.workersAvailable()) {
                    counted = ChunkCensus.of(view, cx, cz);
                    stage = 3;
                    return null;
                }
                if (!slice.workerRoom()) return Status.CONTINUE;
                // On a worker nothing may be read: a cell outside the columns above is unknown.
                final WorldView v = view;
                v.cachedOnly(true);
                comp = () -> ChunkCensus.of(v, cx, cz);
                stage = 2;
                return Status.COMPUTE;
            }
            case 2:
                counted = (ChunkCensus) slice.result();
                view.takeMisses();
                view.cachedOnly(false);
                stage = 3;
                return null;
            case 3: {
                view.clear();
                if (signatures == null) {
                    stage = 5;
                    return null;
                }
                matching = new MatchJob(view, signatures, 0, cx, cx, world.minSection(), world.maxSection(), cz, cz);
                stage = 4;
                return null;
            }
            case 4: {
                Status s = matching.step(slice);
                if (s != Status.DONE) return s;
                stage = 5;
                return null;
            }
            default: {
                Map<String, Object> gen = source.generated(cx, cz);
                if (gen == null) return Status.CONTINUE;
                List<Object> prefabs = new ArrayList<>();
                if (matching != null) {
                    for (PrefabHit h : matching.result()) {
                        if (h.match < MATCH || (families != null && !families.enabled(h.prefab))) continue;
                        hits.add(h);
                        prefabs.add(prefab(h));
                    }
                }
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("cx", (long) cx);
                line.put("cz", (long) cz);
                line.putAll(gen);
                line.putAll(counted.fields);
                line.put("prefabs", prefabs);
                line.putAll(source.live(cx, cz, counted.containerCells));
                held.add(new Line(cz, line));
                done++;
                end(cx, cz);
                return null;
            }
        }
    }

    private void end(int cx, int cz) {
        source.release(cx, cz);
        view = null;
        counted = null;
        matching = null;
        stage = 0;
        next++;
        if (next % width == 0) flush(cz - HOLD);
    }

    private static Map<String, Object> prefab(PrefabHit h) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("prefab", h.prefab);
        m.put("family", h.family);
        m.put("match", (long) h.match);
        m.put("min", list(h.bounds.min()));
        m.put("max", list(h.bounds.max()));
        m.put("rotation", (long) h.rotation);
        return m;
    }

    /** A position as census lines have it. */
    public static List<Object> list(Pos p) {
        List<Object> l = new ArrayList<>();
        l.add((long) p.x);
        l.add((long) p.y);
        l.add((long) p.z);
        return l;
    }

    /** Writes the lines of rows up to {@code row}, with each container's prefab. */
    private void flush(int row) {
        List<Line> keep = new ArrayList<>();
        for (Line l : held) {
            if (l.cz > row) {
                keep.add(l);
                continue;
            }
            List<Object> cs = Json.arr(l.fields.get("containers"));
            if (cs != null) {
                for (Object o : cs) {
                    Map<String, Object> c = Json.obj(o);
                    List<Object> p = c == null ? null : Json.arr(c.get("pos"));
                    if (p == null) continue;
                    PrefabHit in = smallest(((Long) p.get(0)).intValue(), ((Long) p.get(1)).intValue(), ((Long) p.get(2)).intValue());
                    if (in != null) c.put("prefab", in.prefab);
                }
            }
            sink.line(Json.write(l.fields));
        }
        held.clear();
        held.addAll(keep);
        if (row == Integer.MAX_VALUE) return;
        int size = world.sectionSize();
        hits.removeIf(h -> h.bounds.maxZ < (row + 1) * size);
    }

    private PrefabHit smallest(int x, int y, int z) {
        PrefabHit best = null;
        long bestSize = 0;
        for (PrefabHit h : hits) {
            Box b = h.bounds;
            if (x < b.minX || x > b.maxX || y < b.minY || y > b.maxY || z < b.minZ || z > b.maxZ) continue;
            long s = (long) b.sizeX() * b.sizeY() * b.sizeZ();
            if (best == null || s < bestSize || (s == bestSize && h.prefab.compareTo(best.prefab) < 0)) {
                best = h;
                bestSize = s;
            }
        }
        return best;
    }
}
