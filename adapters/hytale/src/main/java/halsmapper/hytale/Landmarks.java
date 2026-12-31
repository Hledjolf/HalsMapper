package halsmapper.hytale;

import com.hypixel.hytale.server.core.HytaleServer;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.Universe;
import halsmapper.core.describe.Sight;
import halsmapper.core.geom.Pos;
import halsmapper.core.json.Json;
import halsmapper.core.landmarks.Candidate;
import halsmapper.core.landmarks.Candidates;
import halsmapper.core.landmarks.Landmark;
import halsmapper.core.landmarks.LandmarkBook;
import halsmapper.core.landmarks.LandmarkJob;
import halsmapper.core.prefab.PrefabHit;
import halsmapper.core.world.WorldView;
import halsmapper.hytale.work.WorkRunner;
import halsmapper.hytale.world.FileStore;
import halsmapper.hytale.world.HytaleCensus;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Each world's landmarks at levels 2 and 3 (V1.1 §2.9.7) and their described names (§2.9.7a): found around players on the
 * survey's slow tick, kept in the world's {@code landmarks.json}, and told to whoever listens (KnowItAll, the events).
 */
public final class Landmarks {
    /** What listens: called on the world's thread, under Hal's Mapper's lock. */
    public interface Listener {
        default void issued(String world, Landmark l) {}

        default void renamed(String world, Landmark l, Landmark.Name old) {}

        default void seen(String world, String player, Landmark l) {}

        /** Each round, on the world's thread, players or not (Proscenium's locales arrive at any time). */
        default void round(String world) {}
    }

    private final Mapper m;
    private final Map<String, LandmarkBook> books = new HashMap<>();
    private final Map<String, List<Candidate>> unique = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Boolean> running = new java.util.concurrent.ConcurrentHashMap<>();
    public final List<Listener> listeners = new CopyOnWriteArrayList<>();
    /** Other mods' named places ({@code halsmapper.landmarks.json}); set at start. */
    public volatile Candidates.Rules rules = new Candidates.Rules();

    /** Camps for Proscenium, when it's installed (PRO-D037); set at start. */
    volatile Camps camps;

    Landmarks(Mapper m) {
        this.m = m;
    }

    /**
     * The operator's {@code landmarks.json} in the plugin's folder: {@code always}, prefab patterns that are always level-2
     * landmarks (§2.9.7, HM-085). Without it, treasure rooms.
     */
    void configure(Path folder) {
        Path f = folder == null ? null : folder.resolve("landmarks.json");
        if (f == null || !java.nio.file.Files.exists(f)) return;
        try {
            Candidates.Rules r = rules;
            if (!r.always(java.nio.file.Files.readString(f, StandardCharsets.UTF_8), "landmarks.json")) {
                m.warn("landmarks.json: " + r.problems.get(r.problems.size() - 1) + "; treasure rooms stay the kind that's always a landmark");
            }
        } catch (java.io.IOException e) {
            m.warn("landmarks.json couldn't be read (" + e.getMessage() + "); treasure rooms stay the kind that's always a landmark");
        }
    }

    /** The world's book, read from its folder the first time. Under the lock. */
    public LandmarkBook book(String world) {
        LandmarkBook b = books.get(world);
        if (b != null) return b;
        String text = m.files.readText(world, "landmarks.json");
        try {
            b = text == null ? new LandmarkBook() : LandmarkBook.fromJson(text);
        } catch (RuntimeException e) {
            m.warn("landmarks.json in " + world + " couldn't be read (" + e.getMessage() + "); it's kept aside and a new one begun");
            m.files.writeText(world, "landmarks.broken.json", text);
            b = new LandmarkBook();
        }
        books.put(world, b);
        return b;
    }

    /** The books that changed, for the periodic save. Under the lock. */
    void save(FileStore.Batch batch) {
        for (Map.Entry<String, LandmarkBook> e : books.entrySet()) {
            if (!e.getValue().dirty()) continue;
            Path f = m.worldFolder(e.getKey());
            if (f == null) continue;
            Map<String, Object> copy = e.getValue().copy();
            batch.add(f.resolve("landmarks.json"), () -> Json.write(copy).getBytes(StandardCharsets.UTF_8));
            e.getValue().saved();
        }
    }

    /** The set pieces standing in a world now (all of them), as other mods registered them. On its thread. */
    void standing(String world, List<Candidate> there, long now) {
        synchronized (m.lock) {
            book(world).standing(there, now, changes(world));
        }
    }

    /** On the survey's slow tick, on the world's thread: a round around the world's players, unless one is still going. */
    void round(WorldState s) {
        for (Listener x : listeners) x.round(s.name);
        if (Boolean.TRUE.equals(running.get(s.name))) return;
        List<String> ids = new ArrayList<>();
        List<Pos> eyes = new ArrayList<>();
        for (PlayerRef p : Universe.get().getPlayers()) {
            if (p.getWorldUuid() == null || !p.getWorldUuid().equals(s.world.getWorldConfig().getUuid())) continue;
            var t = p.getTransform();
            if (t == null || t.getPosition() == null) continue;
            ids.add(p.getUuid().toString());
            eyes.add(new Pos((int) Math.floor(t.getPosition().x), (int) Math.floor(t.getPosition().y) + 1, (int) Math.floor(t.getPosition().z)));
        }
        if (m.standIn(s.world) != null) {
            ids.add("selftest-walker");
            eyes.add(m.standIn(s.world));
        }
        if (camps != null) camps.round(s, eyes);
        if (ids.isEmpty()) return;
        LandmarkJob job = job(s, ids, eyes);
        running.put(s.name, true);
        String refused = m.submit("landmarks", WorkRunner.Priority.BACKGROUND, s.name, null, job, st -> running.put(s.name, false));
        if (refused != null) running.put(s.name, false);
    }

    /** A round for these players at these eyes (the self-test's stand-in player too). On the world's thread. */
    LandmarkJob job(WorldState s, List<String> ids, List<Pos> eyes) {
        startUnique(s);
        LandmarkJob job;
        synchronized (m.lock) {
            LandmarkBook book = book(s.name);
            job = new LandmarkJob(s.name, s.chunks, m.settings.survey ? s.survey : null, m.signatures(), m.families, rules, m.lang, book,
                port(s), changes(s.name), ids, eyes, unique.getOrDefault(s.name, List.of()), s.world.getTick());
        }
        return job;
    }

    /** The generator's one-of-a-kind prefabs are asked for once a world, off its thread. */
    private void startUnique(WorldState s) {
        if (unique.containsKey(s.name)) return;
        unique.put(s.name, List.of());
        halsmapper.hytale.world.GameWork.scheduler().execute(() -> {
            List<Candidate> cs = new ArrayList<>();
            for (Object o : new HytaleCensus(s.world, false).unique()) {
                Map<String, Object> u = Json.obj(o);
                List<Object> p = Json.arr(u.get("pos"));
                cs.add(Candidates.unique(s.name, (String) u.get("name"),
                    new Pos(((Number) p.get(0)).intValue(), ((Number) p.get(1)).intValue(), ((Number) p.get(2)).intValue())));
            }
            s.world.execute(() -> unique.put(s.name, cs));
        });
    }

    private LandmarkJob.Port port(WorldState s) {
        WorldView view = new WorldView(s.chunks);
        return new LandmarkJob.Port() {
            @Override
            public List<PrefabHit> hits(int cx, int cz) {
                // Whole places from the generator's record where it has asked (a village, not its houses); else matching.
                List<PrefabHit> whole = m.generator.hits(s.name, cx, cz, true);
                return whole != null ? whole : s.prefabHits(cx, cz);
            }

            @Override
            public void storeHits(int cx, int cz, List<PrefabHit> hits) {
                s.storePrefabHits(cx, cz, hits);
            }

            @Override
            public boolean clear(Pos eye, Pos to) {
                return Sight.clear(view, eye, to, LandmarkJob.SEE);
            }

            @Override
            public void seen(String player, Landmark l) {
                for (Listener x : listeners) x.seen(s.name, player, l);
            }
        };
    }

    private LandmarkBook.Changes changes(String world) {
        return new LandmarkBook.Changes() {
            @Override
            public void issued(Landmark l) {
                for (Listener x : listeners) x.issued(world, l);
            }

            @Override
            public void renamed(Landmark l, Landmark.Name old) {
                for (Listener x : listeners) x.renamed(world, l, old);
            }
        };
    }
}
