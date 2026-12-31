package halsmapper.hytale;

import halsmapper.core.describe.DescriberConfig;
import halsmapper.core.describe.DescriberData;
import halsmapper.core.describe.Eyecatch;
import halsmapper.core.describe.Materials;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import halsmapper.core.blocks.BlockClass;
import halsmapper.core.inventory.BlockClasses;
import halsmapper.core.lang.Lang;
import halsmapper.core.markers.MarkerBook;
import halsmapper.core.network.NetworkParams;
import halsmapper.core.places.CaveEntranceSearch;
import halsmapper.core.places.FinderNearestSearch;
import halsmapper.core.places.HuntMarkSuggester;
import halsmapper.core.places.NetworkRouteSearch;
import halsmapper.core.hunt.HuntSettings;
import halsmapper.core.places.NetworkSiteDescriber;
import halsmapper.core.places.NetworkRouteDescriber;
import halsmapper.core.places.NetworkSiteSearch;
import halsmapper.core.places.PlacesCore;
import halsmapper.core.places.PrefabPlacesSearch;
import halsmapper.core.prefab.Families;
import halsmapper.core.prefab.PrefabHit;
import halsmapper.core.prefab.SignatureSet;
import halsmapper.core.rooms.RoomOptions;
import halsmapper.core.survey.Survey;
import halsmapper.core.survey.SurveyJob;
import halsmapper.core.survey.Surveys;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.ChunkSource;
import halsmapper.hytale.places.PlacesBridge;
import halsmapper.hytale.world.FileStore;
import halsmapper.hytale.world.HytaleBlocks;
import halsmapper.hytale.world.HytaleChunks;
import halsmapper.hytale.work.WorkRunner;
import hledjolf.halsmapper.api.HalsMapperApi;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Hal's Mapper's running state, apart from Hytale's plugin lifecycle: the tables, the words, the per-world state,
 * the places core and marker book, and the work runner. The core is single-threaded, so every entry into it holds
 * {@link #lock}: commands, API calls, the map provider and every job step (each job is wrapped by {@link #locked}).
 */
public final class Mapper {
    public final Object lock = new Object();
    public final Settings settings;
    public final HytaleBlocks tables;
    public final Lang lang;
    public final String build;
    public final FileStore files;
    public final MarkerBook book;
    public final PlacesCore places;
    public final NetworkSiteSearch.Cache networks = new NetworkSiteSearch.Cache();
    public final Families families = new Families();
    public final Map<String, String> icons;
    public final NetworkParams networkParams;
    /** Treasure hunts (V1.2 §2); set by the plugin at boot. */
    public volatile Hunts hunts;
    private final Map<String, WorldState> worlds = new LinkedHashMap<>();
    /** The world census (operators). */
    public final Census census = new Census(this);
    /** {@code describeSite}'s describer, for signs of life and names (Knowledge). */
    public NetworkSiteDescriber siteDescriber;
    /** Told when a player was given a way ({@code shown} false), or had it marked on their map ({@code shown} true). */
    public volatile RouteNews routed = (player, world, shown) -> {};

    /** See {@link #routed}. */
    public interface RouteNews {
        void had(String player, String world, boolean shown);
    }
    /** Landmarks at levels 2 and 3, per world. */
    public final Landmarks landmarks = new Landmarks(this);
    /** Reading the generator's placements (V1.1 §2.9.11). */
    public final Generator generator = new Generator(this);
    /** Hal's Mapper's own version, from its manifest; set by the plugin. */
    public volatile String version = "unknown";
    private final Path dataFolder;
    private final Consumer<String> warn;
    private volatile WorkRunner runner;
    private volatile SignatureSet signatures;
    private final List<String> problems = new ArrayList<>();

    public Mapper(Settings settings, HytaleBlocks tables, Lang lang, String build, Path dataFolder, Consumer<String> warn) {
        this.settings = settings;
        this.tables = tables;
        this.lang = lang;
        this.build = build;
        this.dataFolder = dataFolder;
        this.warn = warn;
        this.files = new FileStore(this::worldFolder, warn);
        generator.configure(dataFolder);
        landmarks.configure(dataFolder);
        this.icons = Resources.markerIcons();
        String fam = Resources.text("halsmapper/prefabfamilies.json");
        if (fam != null) families.load(fam);

        MarkerBook.Settings ms = new MarkerBook.Settings();
        ms.perViewerCap = settings.markersPerPlayer;
        ms.perModCap = settings.markersPerMod;
        ms.modMarkersOff = settings.modMarkersOff;
        ms.vagueMode = settings.vagueMarkers;
        String saved = files.readBytes(dataFolder.resolve("markers.json")) == null ? null
            : new String(files.readBytes(dataFolder.resolve("markers.json")), java.nio.charset.StandardCharsets.UTF_8);
        MarkerBook b;
        try {
            b = saved == null ? new MarkerBook(System::currentTimeMillis, ms) : MarkerBook.fromJson(saved, System::currentTimeMillis, ms);
        } catch (RuntimeException e) {
            warn.accept("markers.json couldn't be read (" + e.getMessage() + "); starting with no markers");
            b = new MarkerBook(System::currentTimeMillis, ms);
        }
        this.book = b;

        this.places = new PlacesCore(book, System::currentTimeMillis, this::chunkSource);
        String netJson = Resources.text("halsmapper/network.json");
        // Test runs only: extra keys over the shipped ones, e.g. -Dhalsmapper.networkOverrides="mergeSpanBlocks":9999
        String over = System.getProperty("halsmapper.networkOverrides");
        if (over != null && !over.isEmpty()) netJson = netJson.substring(0, netJson.lastIndexOf('}')) + "," + over + "}";
        NetworkParams params = NetworkParams.parse(netJson);
        this.networkParams = params;
        // The network answers caveEntrance too (from its entrance nodes), so it goes first (HM-D008). With the
        // survey on, it answers from the survey's records (V1.1 §2.9).
        places.addSiteSearch(new NetworkSiteSearch(params, new RoomOptions(), networks, surveys));
        places.addSiteSearch(new CaveEntranceSearch());
        NetworkSiteDescriber.Langs langs = player -> lang;
        // What's common around a place, from the world's inventory (HM-D070: this was an empty map, so no plain block
        // could ever be told apart).
        NetworkSiteDescriber.Regions regions = (world, x, z) -> {
            WorldState s = world(world);
            return s == null ? new LinkedHashMap<>() : s.inventory.exposedAround(x, z, NetworkSiteDescriber.REGION_CHUNKS);
        };
        siteDescriber = new NetworkSiteDescriber(networks, langs, regions, surveys, describer(), new PrefabIndex());
        places.setSiteDescriber(siteDescriber);
        places.setPrefabSearch(new PrefabPlacesSearch(new PrefabIndex()));
        // describeRoute (V1.2): shares the network cache with the site search, so a found site routes at once.
        places.setRouteDescriber(new NetworkRouteDescriber(networks, params, langs, (world, x, z) -> new LinkedHashMap<>(), surveys));
        // Contract 0.4: findNearest over the finders and each world's inventory, findRoute over the shared network
        // cache, suggestMark from huntmarks.json.
        places.setNearestSearch(new FinderNearestSearch(
            new FinderNearestSearch.Inventories() {
                @Override
                public halsmapper.core.inventory.Inventory inventory(String world, halsmapper.core.world.ChunkSource src) {
                    WorldState s = world(world);
                    return s == null ? null : s.inventory;
                }

                @Override
                public boolean liveSpawners() {
                    return true;
                }

                @Override
                public void refreshSpawners(String world, int cx0, int cz0, int cx1, int cz1) {
                    WorldState s = world(world);
                    if (s != null) s.refreshSpawners(cx0, cz0, cx1, cz1);
                }
            },
            world -> {
                WorldState s = world(world);
                return s == null ? null : s.entities;
            },
            new halsmapper.core.scan.Clock() {
                @Override public long nowMillis() { return System.currentTimeMillis(); }
                @Override public long tick() { return 0; } // only recorded in summaries; API scans don't name a world tick
            },
            lang, networks));
        places.setRouteSearch(new NetworkRouteSearch(networks, params, surveys));
        HuntSettings marks = new HuntSettings();
        String marksText = Resources.text("halsmapper/huntmarks.json");
        if (marksText != null) {
            try {
                marks.loadMarks(marksText);
            } catch (RuntimeException e) {
                warn.accept("huntmarks.json couldn't be read (" + e.getMessage() + "); suggestMark uses the defaults");
            }
        }
        places.setMarkSuggester(new HuntMarkSuggester(marks, networks));
    }

    // ---------------------------------------------------------------------------------------------------
    // Survey (V1.1 §2.9)
    // ---------------------------------------------------------------------------------------------------

    private volatile boolean noWorkersTold;

    /** Each world's survey, for searches, routes and hunts; none when the operator turned the survey off. */
    public final Surveys surveys = new Surveys() {
        @Override
        public Survey forWorld(String world) {
            if (!settings.survey) return null;
            WorldState s = world(world);
            return s == null ? null : s.survey;
        }

        @Override
        public SurveyJob.NoWorkers noWorkers() {
            return Mapper.this::noWorkers;
        }

        @Override
        public int maxRadius() {
            return settings.surveySearchRadius;
        }
    };

    /** Once per run: the survey is much faster with CommandDeck's worker threads (V1.1 §2.9.3). */
    void noWorkers() {
        if (noWorkersTold) return;
        noWorkersTold = true;
        warn.accept("Hal's Mapper's survey is much faster with CommandDeck's worker threads (WorkWorkerThreads >= 1).");
    }

    /** A survey region file's index fits in this many plain bytes (a full region's is about 2.8 KB). */
    private static final int SURVEY_HEAD_BYTES = 4096;

    /**
     * Opens a world's survey region files ({@code network/<rx>_<rz>.hmn}) lazily: only each file's index is read
     * here (its first few kilobytes); a region's records are read when something needs them, on a worker (the
     * store's {@link halsmapper.core.survey.SurveyStore.Files} port). Reading them all at boot ran a 2 GB server
     * out of memory on a lived-in world (2026-11-11: 4,117 records).
     */
    private void loadSurvey(WorldState s) {
        s.surveyStore.setCapBytes(settings.surveyCacheMegabytes * 1024L * 1024L);
        Path folder = worldFolder(s.name);
        if (folder == null) return;
        final Path dir = folder.resolve("network");
        s.surveyStore.setFiles((rx, rz) -> files.readSurvey(dir.resolve(rx + "_" + rz + ".hmn")));
        if (!java.nio.file.Files.isDirectory(dir)) return;
        java.util.List<Path> paths = new ArrayList<>();
        try (java.util.stream.Stream<Path> list = java.nio.file.Files.list(dir)) {
            list.filter(p -> p.getFileName().toString().endsWith(".hmn")).forEach(paths::add);
        } catch (java.io.IOException e) {
            warn.accept("couldn't list " + dir + ": " + e.getMessage());
            return;
        }
        java.util.Collections.sort(paths);
        int regions = 0, indexed = 0, records = 0;
        for (Path p : paths) {
            String name = p.getFileName().toString();
            String[] xz = name.substring(0, name.length() - 4).split("_");
            int rx, rz;
            try {
                rx = Integer.parseInt(xz[0]);
                rz = Integer.parseInt(xz[1]);
            } catch (RuntimeException e) {
                continue;
            }
            regions++;
            int n = s.surveyStore.addRegionFile(rx, rz, files.readSurveyHead(p, SURVEY_HEAD_BYTES));
            if (n >= 0) {
                indexed++;
                records += n;
            }
        }
        if (regions > 0) {
            warn.accept(s.name + ": " + regions + " survey regions on disk, " + indexed + " indexed (" + records
                + " records); " + (regions - indexed) + " in an older format, read when the survey reaches them and written back in the new one");
        }
    }

    /**
     * A world's changed survey regions, into the batch. Under the lock: only the region's record list is copied
     * here; the encoding (megabytes for a busy region) happens when the batch is written, outside the lock. Records
     * are replaced, not edited, when a chunk is surveyed again (a verify only flips {@code source}), so the copy is
     * a consistent snapshot.
     */
    private void saveSurvey(WorldState s, FileStore.Batch b) {
        Path dir = worldFolder(s.name);
        if (dir == null) return;
        for (int[] r : s.surveyStore.takeChangedRegions()) {
            final List<halsmapper.core.network.SurveyRecord> recs = s.surveyStore.region(r[0], r[1]);
            b.add(dir.resolve("network").resolve(r[0] + "_" + r[1] + ".hmn"),
                () -> FileStore.compressSurvey(halsmapper.core.network.SurveyCodec.encode(recs)));
        }
    }

    /** A world's changed inventory regions into the batch: copied under the lock, encoded when the batch is written. */
    private void saveInventory(WorldState s, FileStore.Batch b) {
        // Under the lock only the changed records are copied; encoding happens when the batch is written.
        for (halsmapper.core.inventory.Inventory.Pending p : s.inventory.takeChanged()) {
            b.add(files.regionPath(s.name, p.rx, p.rz), p::encode);
        }
    }

    /**
     * The background survey's heartbeat (V1.1 §2.9.3), every few seconds from the plugin's ticker: for each world,
     * on its thread, tell the survey where the players and anchors are, re-check change counters near players, and
     * submit a background job when there's work and none is running.
     */
    public void surveyTick() {
        try {
            generator.tick();
        } catch (RuntimeException e) {
            warn.accept("generator: " + e);
        }
        if (!settings.survey) return;
        List<WorldState> states;
        synchronized (lock) {
            states = new ArrayList<>(worlds.values());
        }
        for (WorldState s : states) {
            if (s.surveyRunning) continue;
            s.world.execute(() -> surveyOnWorld(s));
        }
    }

    /** Once a second: each world's {@link halsmapper.hytale.world.WholeColumns} round, on its thread. */
    public void columnsTick() {
        List<WorldState> states;
        synchronized (lock) {
            states = new ArrayList<>(worlds.values());
        }
        for (WorldState s : states) {
            s.world.execute(() -> {
                try {
                    s.columns.round();
                } catch (RuntimeException e) {
                    warn.accept("whole columns, " + s.name + ": " + e);
                }
            });
        }
    }

    private void surveyOnWorld(WorldState s) {
        landmarks.round(s);
        List<halsmapper.core.geom.Pos> players = new ArrayList<>();
        for (com.hypixel.hytale.server.core.universe.PlayerRef p : Universe.get().getPlayers()) {
            if (p.getWorldUuid() == null || !p.getWorldUuid().equals(s.world.getWorldConfig().getUuid())) continue;
            com.hypixel.hytale.math.vector.Transform t = p.getTransform();
            if (t == null || t.getPosition() == null) continue;
            players.add(new halsmapper.core.geom.Pos((int) Math.floor(t.getPosition().x), (int) Math.floor(t.getPosition().y),
                (int) Math.floor(t.getPosition().z)));
        }
        if (standIn(s.world) != null) players.add(standIn(s.world));
        synchronized (lock) {
            s.survey.setPlayers(players);
            // Anchors: the world's origin (spawn is near it on a default world), then every marker in this world.
            List<halsmapper.core.geom.Pos> anchors = new ArrayList<>();
            anchors.add(new halsmapper.core.geom.Pos(0, 0, 0));
            for (halsmapper.core.markers.Marker mk : book.all()) {
                if (s.name.equals(mk.pos.world)) anchors.add(mk.pos.pos());
            }
            s.survey.setAnchors(anchors);
            int size = s.chunks.sectionSize(), r = settings.surveyPlayerRadius;
            for (halsmapper.core.geom.Pos p : players) {
                int cx = Math.floorDiv(p.x, size), cz = Math.floorDiv(p.z, size);
                s.revalidate(cx - r, cz - r, cx + r, cz + r);
            }
            if (s.surveyRunning || s.survey.next() == null) return;
            s.surveyRunning = true;
            String refused = submit("survey", WorkRunner.Priority.BACKGROUND, s.name, null,
                SurveyJob.background(s.survey, 64, this::noWorkers), st -> s.surveyRunning = false);
            if (refused != null) s.surveyRunning = false;
        }
    }

    /** Every world's state made so far. Under the lock. */
    public java.util.Collection<WorldState> worldStates() {
        return new ArrayList<>(worlds.values());
    }

    private DescriberData describerData;

    /** What descriptions use: sizes and tiers, what catches the eye, what floors and walls are called. A bad file is left out. */
    public DescriberData describer() {
        if (describerData != null) return describerData;
        DescriberConfig cfg = DescriberConfig.defaults();
        Eyecatch eye = new Eyecatch();
        Materials made = new Materials();
        try {
            cfg = DescriberConfig.parse(Resources.text("halsmapper/describer.json"));
            eye.load(Resources.text("halsmapper/eyecatch.json"));
            made.load(Resources.text("halsmapper/materials.json"));
        } catch (RuntimeException e) {
            problems.add("descriptions are plainer: " + e.getMessage());
        }
        describerData = new DescriberData(cfg, eye, made);
        return describerData;
    }

    /** Block classes: the shipped file, then other mods' sidecars (none read yet in 1.0). */
    public static BlockClasses blockClasses(List<String> problems) {
        BlockClasses c = new BlockClasses();
        String t = Resources.text("halsmapper/blockclasses.json");
        if (t == null) {
            problems.add("blockclasses.json is missing from the jar");
        } else {
            problems.addAll(c.merge(t, "blockclasses.json"));
        }
        return c;
    }

    void warn(String text) {
        warn.accept(text);
    }

    public List<String> problems() {
        return problems;
    }

    // ---------------------------------------------------------------------------------------------------
    // Worlds
    // ---------------------------------------------------------------------------------------------------

    /**
     * Each world's folder once known. At shutdown the game removes its worlds before plugins stop, so the final save
     * (markers, hunts) can no longer look a world up (log 2026-11-11: "no folder for world default").
     */
    private final java.util.Map<String, Path> knownFolders = new java.util.concurrent.ConcurrentHashMap<>();

    /** {@code <world save folder>/mods/HalsMapper}; remembered after the first lookup, so it works after the world is gone. */
    public Path worldFolder(String world) {
        WorldState s = worlds.get(world);
        World w = s != null ? s.world : (Universe.get() == null ? null : Universe.get().getWorld(world));
        if (w == null || w.getSavePath() == null) return knownFolders.get(world);
        Path f = w.getSavePath().resolve("mods").resolve("HalsMapper");
        knownFolders.put(world, f);
        return f;
    }

    /** The worlds Hal's Mapper knows. Under the lock. */
    public List<String> worldNames() {
        return new ArrayList<>(worlds.keySet());
    }

    /** The world's state, made on first use; null when there's no such world. Call under the lock. */
    public WorldState world(String name) {
        WorldState s = worlds.get(name);
        if (s != null) return s;
        Universe u = Universe.get();
        World w = u == null ? null : u.getWorld(name);
        if (w == null) return null;
        s = new WorldState(w, new HytaleChunks(w, tables, build), settings.cacheMegabytes * 1024L * 1024L, networkParams, settings);
        // Prefabs come from the generator's own record where it has been asked (V1.1 §2.9.11 e).
        s.placed = (cx, cz) -> generator.hits(name, cx, cz);
        worlds.put(name, s);
        loadSurvey(s);
        // The world's own markers (design V1.0 §6), merged into the one book the map provider and API use.
        Path mf = worldFolder(name);
        byte[] saved = mf == null ? null : files.readBytes(mf.resolve("markers.json"));
        if (saved != null) {
            try {
                book.merge(new String(saved, java.nio.charset.StandardCharsets.UTF_8));
            } catch (RuntimeException e) {
                warn.accept(name + "'s markers.json couldn't be read (" + e.getMessage() + "); its markers are left out");
            }
        }
        // Read now, as the world opens, not in the middle of a job.
        landmarks.book(name);
        return s;
    }

    private ChunkSource chunkSource(String name) {
        WorldState s = world(name);
        return s == null ? null : s.chunks;
    }

    /**
     * Saves a world's changed regions and drops its state (the world is closing). Not under the lock: it's taken to gather
     * what to write, and let go before the encoding and the disk, so the other worlds don't wait for this one.
     */
    public void closeWorld(String name) {
        FileStore.Batch b = new FileStore.Batch();
        synchronized (lock) {
            generator.close(name, b);
            WorldState s = worlds.remove(name);
            if (s != null) {
                // Records waiting on a region that wasn't read yet: read it now, so they're written with it.
                s.surveyStore.loadPendingNow();
                saveInventory(s, b);
                saveSurvey(s, b);
            }
        }
        b.writeAll(files);
    }

    /** Saves every world's changed regions and the marker book, at once. Under the lock (at shutdown). */
    public void saveAll() {
        for (WorldState s : worlds.values()) s.surveyStore.loadPendingNow();
        prepareSave().writeAll(files);
    }

    /**
     * Everything {@link #saveAll} writes, gathered under the lock, to write with {@link FileStore.Batch#writeAll}
     * after letting it go (the periodic save), so no job waits on the disk.
     */
    public FileStore.Batch prepareSave() {
        FileStore.Batch b = new FileStore.Batch();
        for (WorldState s : worlds.values()) {
            saveInventory(s, b);
            saveSurvey(s, b);
        }
        if (hunts != null) hunts.saveAll(b);
        landmarks.save(b);
        generator.save(b);
        // Each world's markers in its own folder; the plugin's file keeps the id counter (and markers of a world
        // whose folder isn't known, which shouldn't happen).
        java.util.Set<String> written = new java.util.TreeSet<>();
        java.util.Set<String> names = new java.util.TreeSet<>(book.worlds());
        names.addAll(worlds.keySet());
        for (String w : names) {
            Path f = worldFolder(w);
            if (f == null) continue;
            b.add(f.resolve("markers.json"), book.toJson(w).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            written.add(w);
        }
        String rest = book.toJson("");
        for (String w : book.worlds()) {
            if (!written.contains(w)) {
                rest = book.toJson();
                warn.accept("no folder for world " + w + ": its markers stay in the plugin's markers.json");
                break;
            }
        }
        b.add(dataFolder.resolve("markers.json"), rest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return b;
    }

    // ---------------------------------------------------------------------------------------------------
    // Work
    // ---------------------------------------------------------------------------------------------------

    public void useRunner(WorkRunner r) {
        runner = r;
    }

    public WorkRunner runner() {
        return runner;
    }

    /** How long our own work holds the lock, and waits for it. */
    public final halsmapper.hytale.work.Holds holds = new halsmapper.hytale.work.Holds();
    /** Test runs only: a stand-in player's place in the default world, for the survey, the reader and landmarks; else null. */
    volatile halsmapper.core.geom.Pos standIn;

    /** The stand-in's place, when there is one and this is its world. */
    halsmapper.core.geom.Pos standIn(World w) {
        halsmapper.core.geom.Pos p = standIn;
        return p != null && w == Universe.get().getDefaultWorld() ? p : null;
    }

    /** A job stepped under the lock (one that takes it in parts, under those parts); it keeps the last step's wait for the lock, for slow-step reports. */
    public final class Locked implements Stepper {
        public final Stepper inner;
        /** How long the last step waited for the lock, in nanoseconds. */
        public volatile long lastWaitNanos;
        private final String name;

        /** For a job that takes the lock itself, part by part. */
        private final halsmapper.core.work.LockedInParts.Guard guard = new halsmapper.core.work.LockedInParts.Guard() {
            @Override
            public <T> T under(java.util.function.Supplier<T> part) {
                long mark = holds.mark(), t0 = System.nanoTime();
                synchronized (lock) {
                    long t1 = System.nanoTime();
                    lastWaitNanos += t1 - t0;
                    try {
                        return part.get();
                    } finally {
                        holds.held(name, t1 - t0, System.nanoTime() - t1, mark, Locked.this::parts);
                    }
                }
            }
        };

        /** The inner job's longest parts so far, for reports; empty when it doesn't keep them. */
        public String parts() {
            if (inner instanceof halsmapper.core.survey.SurveyJob) {
                halsmapper.core.survey.SurveyJob j = (halsmapper.core.survey.SurveyJob) inner;
                return j.timings() + "; " + j.state();
            }
            return inner instanceof halsmapper.core.landmarks.LandmarkJob ? ((halsmapper.core.landmarks.LandmarkJob) inner).timings() : "";
        }

        Locked(String name, Stepper inner) {
            this.name = name;
            this.inner = inner;
        }

            @Override
            public Status step(Slice slice) {
                Stepper s = inner;
                lastWaitNanos = 0;
                if (s instanceof halsmapper.core.work.LockedInParts) {
                    try {
                        return ((halsmapper.core.work.LockedInParts) s).step(slice, guard);
                    } catch (RuntimeException | Error e) {
                        warn.accept("a job failed: " + e + " at " + where(e));
                        throw e;
                    }
                }
                long mark = holds.mark(), t0 = System.nanoTime();
                synchronized (lock) {
                    long t1 = System.nanoTime();
                    lastWaitNanos = t1 - t0;
                    try {
                        return s.step(slice);
                    } catch (RuntimeException | Error e) {
                        // Runners treat a throw as FAILED; say why, so a bug doesn't vanish.
                        warn.accept("a job failed: " + e + " at " + where(e));
                        throw e;
                    } finally {
                        holds.held(name, lastWaitNanos, System.nanoTime() - t1, mark, this::parts);
                    }
                }
            }

            @Override
            public String failure() {
                synchronized (lock) {
                    return inner.failure();
                }
            }

            /**
             * The computation runs on a worker without the lock: it reads only the job's own copies (the survey's
             * snapshot, its records), never the core's shared state or the game.
             */
            @Override
            public java.util.function.Supplier<Object> computation() {
                synchronized (lock) {
                    return inner.computation();
                }
            }
    }

    /** The first few stack frames, for one log line. */
    static String where(Throwable e) {
        StringBuilder b = new StringBuilder();
        StackTraceElement[] st = e.getStackTrace();
        for (int i = 0; i < st.length && i < 4; i++) {
            if (i > 0) b.append(" < ");
            b.append(st[i].getClassName().substring(st[i].getClassName().lastIndexOf('.') + 1)).append('.')
                .append(st[i].getMethodName()).append(':').append(st[i].getLineNumber());
        }
        return b.toString();
    }

    /** Submits a job; returns null when accepted, else why not. */
    public String submit(String name, WorkRunner.Priority p, String world, String player, Stepper job, Consumer<Stepper.Status> done) {
        WorkRunner r = runner;
        if (r == null) return "Hal's Mapper isn't ready yet.";
        return r.submit(name, p, world, player, new Locked(name, job), done == null ? st -> {} : done);
    }

    /** Submits the places core's new jobs to the named world (the API call's world). Under the lock. */
    public void drainPlaces(PlacesCore core, String world) {
        for (Stepper s : core.drainJobs()) {
            String refused = submit("places", WorkRunner.Priority.NORMAL, world, null, s, null);
            if (refused != null) warn.accept("a places job was refused: " + refused);
        }
    }

    /** Installs the {@code halsmapper.places} factory (contract §2). */
    public void installApi() {
        HalsMapperApi.install(modId -> new PlacesBridge(lock, places, modId, this::drainPlaces, generator, System::currentTimeMillis));
    }

    // ---------------------------------------------------------------------------------------------------
    // Prefabs
    // ---------------------------------------------------------------------------------------------------

    public void useSignatures(SignatureSet s) {
        signatures = s;
    }

    public SignatureSet signatures() {
        return signatures;
    }

    /** The prefab index behind {@code findPrefabs}: signatures, families, and hits cached in each world's inventory. */
    private final class PrefabIndex implements PrefabPlacesSearch.Index {
        @Override
        public SignatureSet signatures() {
            return signatures;
        }

        @Override
        public Families families() {
            return families;
        }

        @Override
        public List<PrefabHit> hits(String world, int cx, int cz) {
            WorldState s = worlds.get(world);
            return s == null ? null : s.prefabHits(cx, cz);
        }

        @Override
        public void store(String world, int cx, int cz, List<PrefabHit> hits) {
            WorldState s = world(world);
            if (s != null) s.storePrefabHits(cx, cz, hits);
        }
    }

    /** The DNC ignore list as block classes. */
    public List<BlockClass> dncIgnore() {
        List<BlockClass> out = new ArrayList<>();
        for (String id : settings.dncIgnore) {
            BlockClass c = BlockClass.byId(id);
            if (c != null) out.add(c);
        }
        return out;
    }
}
