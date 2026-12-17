package halsmapper.hytale;

import com.hypixel.hytale.server.core.HytaleServer;
import com.hypixel.hytale.server.core.universe.world.World;
import halsmapper.core.census.CensusJob;
import halsmapper.core.json.Json;
import halsmapper.core.prefab.SignatureSet;
import halsmapper.core.work.Stepper;
import halsmapper.hytale.work.WorkRunner;
import halsmapper.hytale.world.HytaleCensus;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code /hm census} (V1.1 section 2.9.8): runs a {@link CensusJob} over a world and writes
 * {@code <world>/mods/HalsMapper/census/<seed>/}: {@code census.jsonl} (a line a chunk), {@code world.json} (what was
 * counted) and {@code README.md} (every field). One at a time.
 */
public final class Census {
    /** The widest: 128 x 128 chunks. */
    public static final int MAX_RADIUS = 64;

    /** What a census tells whoever started it. Called on any thread. */
    public interface Listener {
        void progress(int percent, int done, int total, long seconds);

        void finished(Path folder, int done, int absent, long seconds, boolean failed);
    }

    private final Mapper m;
    private CensusJob running;

    Census(Mapper m) {
        this.m = m;
    }

    /** Null when it started; else the language key of why not. */
    public synchronized String start(World w, int cx, int cz, int radius, boolean makeNew, Listener l) {
        if (running != null) return "cmd.census.already";
        SignatureSet sigs = m.signatures();
        if (sigs == null) return "cmd.census.tooSoon";
        Path folder = m.worldFolder(w.getName());
        if (folder == null) return "cmd.census.noFolder";
        Path dir = folder.resolve("census").resolve(String.valueOf(HytaleCensus.seed(w)));
        BufferedWriter out;
        try {
            Files.createDirectories(dir);
            out = Files.newBufferedWriter(dir.resolve("census.jsonl"), StandardCharsets.UTF_8);
        } catch (IOException e) {
            m.warn("census: couldn't write in " + dir + ": " + e.getMessage());
            return "cmd.census.noFolder";
        }
        WorldState ws;
        synchronized (m.lock) {
            ws = m.world(w.getName());
        }
        if (ws == null) return "cmd.census.noFolder";
        HytaleCensus source = new HytaleCensus(w, makeNew);
        source.warn = m::warn;
        long started = System.currentTimeMillis();
        int[] told = {0};
        String[] failed = new String[1];
        CensusJob[] self = new CensusJob[1];
        CensusJob.Sink sink = line -> {
            try {
                out.write(line);
                out.write('\n');
                out.flush();
            } catch (IOException e) {
                if (failed[0] == null) failed[0] = e.getMessage();
                self[0].stop();
            }
        };
        CensusJob job = new CensusJob(ws.chunks, source, sigs, m.families, sink, cx - radius, cz - radius, 2 * radius);
        self[0] = job;
        Stepper telling = new Stepper() {
            @Override
            public Status step(halsmapper.core.work.Slice slice) {
                Status s = job.step(slice);
                int at = job.done() + job.absent(), percent = (int) (100L * at / job.total());
                if (percent >= told[0] + 10) {
                    told[0] = percent - percent % 10;
                    if (told[0] < 100) l.progress(told[0], at, job.total(), (System.currentTimeMillis() - started) / 1000);
                }
                return s;
            }

            @Override
            public String failure() {
                return job.failure();
            }

            @Override
            public java.util.function.Supplier<Object> computation() {
                return job.computation();
            }
        };
        running = job;
        String refused = m.submit("census", WorkRunner.Priority.BACKGROUND, w.getName(), null, telling, st -> {
            synchronized (this) {
                running = null;
            }
            long seconds = (System.currentTimeMillis() - started) / 1000;
            // The one-of-a-kind prefabs are waited for, so not here on the world's thread.
            halsmapper.hytale.world.GameWork.scheduler().execute(() -> {
                boolean bad = st != Stepper.Status.DONE || failed[0] != null;
                if (failed[0] != null) m.warn("census: writing failed: " + failed[0]);
                try {
                    out.close();
                    Files.writeString(dir.resolve("world.json"), about(w, source, job, cx, cz, radius, makeNew, seconds, bad) + "\n", StandardCharsets.UTF_8);
                    String readme = Resources.text("halsmapper/census-readme.md");
                    if (readme != null) Files.writeString(dir.resolve("README.md"), readme, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    m.warn("census: couldn't finish " + dir + ": " + e.getMessage());
                    bad = true;
                }
                l.finished(dir, job.done(), job.absent(), seconds, bad);
            });
        });
        if (refused != null) {
            running = null;
            m.warn("census refused: " + refused);
            return "cmd.census.already";
        }
        return null;
    }

    private String about(World w, HytaleCensus source, CensusJob job, int cx, int cz, int radius, boolean makeNew, long seconds, boolean failed) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("schema", 1L);
        o.put("world", w.getName());
        o.put("seed", HytaleCensus.seed(w));
        o.put("game", m.build);
        o.put("halsMapper", m.version);
        Map<String, Object> area = new LinkedHashMap<>();
        area.put("firstChunkX", (long) (cx - radius));
        area.put("firstChunkZ", (long) (cz - radius));
        area.put("width", 2L * radius);
        o.put("area", area);
        o.put("generatedNewChunks", makeNew);
        o.put("chunksCounted", (long) job.done());
        o.put("chunksNeverGenerated", (long) job.absent());
        o.put("seconds", seconds);
        o.put("complete", !failed && job.done() + job.absent() == job.total());
        o.put("uniquePrefabs", source.unique());
        return Json.write(o);
    }

    /** False when none is running. */
    public synchronized boolean stop() {
        if (running == null) return false;
        running.stop();
        return true;
    }
}
