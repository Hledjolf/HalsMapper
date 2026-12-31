package halsmapper.hytale;

import com.hypixel.hytale.server.core.HytaleServer;
import com.hypixel.hytale.server.core.event.events.BootEvent;
import com.hypixel.hytale.server.core.modules.interaction.interaction.config.server.OpenCustomUIInteraction;
import com.hypixel.hytale.server.core.permissions.PermissionsModule;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.plugin.JavaPluginInit;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.events.AddWorldEvent;
import com.hypixel.hytale.server.core.universe.world.events.RemoveWorldEvent;
import com.hypixel.hytale.server.core.util.thread.TickingThread;
import halsmapper.core.inventory.BlockClasses;
import halsmapper.core.lang.Lang;
import halsmapper.core.prefab.PrefabCatalog;
import halsmapper.core.prefab.Rarity;
import halsmapper.core.prefab.SignatureBuilder;
import halsmapper.core.work.Stepper;
import halsmapper.hytale.command.HmCommand;
import halsmapper.hytale.work.CommandDeckRunner;
import halsmapper.hytale.work.TestRunner;
import halsmapper.hytale.work.WorkApi;
import halsmapper.hytale.work.WorkRunner;
import halsmapper.hytale.world.FileStore;
import halsmapper.hytale.world.HytaleBlocks;
import halsmapper.hytale.world.HytaleGenerator;
import halsmapper.hytale.world.HytalePrefabs;
import hledjolf.halsmapper.api.HalsMapperApi;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Hal's Mapper for Hytale. Setup registers the command, permission, events and block-change systems; boot (once
 * every asset and mod has loaded) builds the block tables, words and places core, picks the work runner, installs
 * the {@code halsmapper.places} API, adds the map marker provider to every world, and starts reading the server's
 * prefabs for signatures in the background.
 */
public final class HalsMapperPlugin extends JavaPlugin {
    /** Ticks between saves of the inventory and the marker book. */
    static final long SAVE_EVERY_TICKS = TickingThread.TPS * 60L;
    private final java.util.Map<String, HmMarkerProvider> providers = new java.util.concurrent.ConcurrentHashMap<>();

    private volatile Mapper mapper;
    private volatile TestRunner testRunner;
    private volatile ScheduledFuture<?> ticker;
    private long tick;

    public HalsMapperPlugin(JavaPluginInit init) {
        super(init);
    }

    Mapper mapper() {
        return mapper;
    }

    private void info(String m) {
        getLogger().atInfo().log("[HalsMapper] %s", m);
    }

    private void warn(String m) {
        getLogger().atWarning().log("[HalsMapper] %s", m);
    }

    @Override
    protected void setup() {
        PermissionsModule.registerPermission(Permissions.OP);
        getCommandRegistry().registerCommand(new HmCommand(this::mapper));
        BlockEvents.Plugin p = this::mapper;
        getEntityStoreRegistry().registerSystem(new BlockEvents.Placed(p));
        getEntityStoreRegistry().registerSystem(new BlockEvents.Broken(p));
        getEntityStoreRegistry().registerSystem(new BlockEvents.EnvironmentBroken(p));
        getEntityStoreRegistry().registerSystem(new BlockEvents.Used(p));
        // The hunt note's page (HM-006 P11): our note item's right-click opens it.
        OpenCustomUIInteraction.registerCustomPageSupplier(this, NotePage.class, Hunts.PAGE, new NotePage());
        getEventRegistry().register(BootEvent.class, e -> boot());
        getEventRegistry().registerGlobal(AddWorldEvent.class, e -> addProvider(e.getWorld()));
        getEventRegistry().registerGlobal(RemoveWorldEvent.class, e -> {
            providers.remove(e.getWorld().getName());
            Mapper m = mapper;
            if (m == null) return;
            m.closeWorld(e.getWorld().getName());
        });
    }

    private synchronized void boot() {
        Path data = getDataDirectory();
        FileStore files = new FileStore(w -> null, this::warn);
        Settings settings = new Settings();
        byte[] cfg = files.readBytes(data.resolve("config.json"));
        for (String problem : settings.load(cfg == null ? null : new String(cfg, StandardCharsets.UTF_8))) warn(problem);
        files.writeBytes(data.resolve("config.json"), settings.toJson().getBytes(StandardCharsets.UTF_8));

        List<String> problems = new ArrayList<>();
        BlockClasses classes = Mapper.blockClasses(problems);
        HytaleBlocks tables = HytaleBlocks.build(classes, problems);
        Lang lang = Resources.lang("en-US", problems);
        for (String problem : problems) warn(problem);
        String build = HytaleServer.class.getPackage() == null ? null : HytaleServer.class.getPackage().getImplementationVersion();
        Mapper m = new Mapper(settings, tables, lang, build == null ? "unknown" : build, data, this::warn);
        m.version = getManifest().getVersion().toString();
        Sidecars.read(m.describer(), m.landmarks.rules, this::info, this::warn);
        m.useRunner(pickRunner());
        new Knowledge(m).install(m.siteDescriber, this::info);
        // Every none or failed answer to another mod, one line (HM-D045).
        m.places.log = this::info;
        m.hunts = new Hunts(m, this::warn);
        mapper = m;
        halsmapper.hytale.work.LockWatch.startIfAsked(m.lock);
        m.installApi();

        Universe u = Universe.get();
        if (u != null) {
            for (World w : u.getWorlds().values()) addProvider(w);
        }
        long stepNanos = 1_000_000_000L / TickingThread.TPS;
        if (ticker == null) ticker = halsmapper.hytale.world.GameWork.scheduler().scheduleAtFixedRate(this::tick, stepNanos, stepNanos, TimeUnit.NANOSECONDS);
        halsmapper.hytale.world.GameWork.scheduler().execute(this::readPrefabs);
        int tall = 0;
        StringBuilder tallSome = new StringBuilder();
        for (int bi = 0; bi < tables.blocks.size(); bi++) {
            halsmapper.core.blocks.BlockInfo b = tables.blocks.get(bi);
            if (b == null || !b.protrudes) continue;
            if (tall++ < 4) tallSome.append(tallSome.length() == 0 ? "" : ", ").append(b.key);
        }
        info("ready: " + tables.blockCount + " block types (" + tall + " with hitboxes reaching outside their cell, e.g. " + tallSome
            + "), " + m.runner().describe());
        info(HytaleGenerator.VERSION_NOTE);
    }

    /** CommandDeck's slicer when it's there; the test runner only when asked for; otherwise refuse jobs. */
    private WorkRunner pickRunner() {
        boolean api = WorkApi.present();
        // CommandDeckRunner (which names the work API's types) is touched only when the API is there.
        if (api && CommandDeckRunner.installed()) {
            CommandDeckRunner.slowLog = this::warn;
            return new CommandDeckRunner();
        }
        String why = api ? "CommandDeck's work slicer isn't running"
            : "Hal's Mapper needs CommandDeck 1.3 or later (its work slicer)";
        if ("1".equals(System.getProperty("halsmapper.testScheduler"))) {
            warn(why + "; using the test runner (halsmapper.testScheduler=1). Not for real servers.");
            TestRunner t = new TestRunner((world, r) -> {
                Universe u = Universe.get();
                World w = u == null ? null : world == null ? u.getDefaultWorld() : u.getWorld(world);
                if (w == null) return false;
                w.execute(r);
                return true;
            });
            testRunner = t;
            return t;
        }
        warn(why + ". Scans, finders and change reports are refused until it's installed.");
        return new WorkRunner.Unavailable(why + ".");
    }

    private void addProvider(World w) {
        Mapper m = mapper;
        if (m == null || w == null || w.getWorldMapManager() == null) return;
        // Make the world's state now, so its markers.json is in the book before the map first asks.
        synchronized (m.lock) {
            m.world(w.getName());
        }
        HmMarkerProvider p = new HmMarkerProvider(m, this::warn);
        providers.put(w.getName(), p);
        w.getWorldMapManager().addMarkerProvider(HmMarkerProvider.KEY, p);
    }

    /** Once a second: each world's marker snapshot is rebuilt on that world's own thread (V1.0 §4.3, "Threads"). */
    private void refreshMarkers() {
        Universe u = Universe.get();
        if (u == null) return;
        for (java.util.Map.Entry<String, HmMarkerProvider> e : providers.entrySet()) {
            World w = u.getWorld(e.getKey());
            if (w == null) continue;
            HmMarkerProvider p = e.getValue();
            w.execute(() -> {
                try {
                    p.refresh(w);
                } catch (Throwable t) {
                    getLogger().atWarning().withCause(t).log("[HalsMapper] marker snapshot for %s failed", w.getName());
                }
            });
        }
    }

    /** The marker provider of a world, or null (for the self-test). */
    HmMarkerProvider provider(String world) {
        return providers.get(world);
    }

    /** Background: list and read the enabled families' prefabs, then build their signatures as a sliced job. */
    private void readPrefabs() {
        Mapper m = mapper;
        if (m == null) return;
        try {
            List<String> problems = new ArrayList<>();
            info("reading prefabs for signatures (background)");
            long t0 = System.nanoTime();
            TreeMap<String, Path> files = HytalePrefabs.files(problems);
            PrefabCatalog catalog = HytalePrefabs.read(files, m.families, m.tables.blocks, problems);
            for (String p : problems) warn(p);
            info("read " + catalog.size() + " of " + files.size() + " prefabs in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
            SignatureBuilder.Options options = new SignatureBuilder.Options();
            options.mirrors = false; // HM-005 P7: placement only rotates.
            SignatureBuilder builder = new SignatureBuilder(catalog, m.families, Rarity.byClass(m.tables.blocks), m.tables.blocks, options);
            // Pure arithmetic over the catalog just read: one computation on a worker thread when there is one (a
            // single big prefab's orientation took 24 ms as a game-thread grain and strict mode failed the job, survey
            // smoke run 2026-11-10); the sliced builder otherwise.
            halsmapper.core.prefab.SignatureSet[] built = new halsmapper.core.prefab.SignatureSet[1];
            Stepper job = new Stepper() {
                private boolean sliced;
                private boolean waiting;
                private java.util.function.Supplier<Object> comp;

                @Override
                public Status step(halsmapper.core.work.Slice slice) {
                    if (waiting) {
                        built[0] = (halsmapper.core.prefab.SignatureSet) slice.result();
                        return Status.DONE;
                    }
                    if (!sliced && slice.workersAvailable()) {
                        if (!slice.workerRoom()) return Status.CONTINUE;
                        comp = () -> SignatureBuilder.buildAll(catalog, m.families, Rarity.byClass(m.tables.blocks), m.tables.blocks, options);
                        waiting = true;
                        return Status.COMPUTE;
                    }
                    sliced = true;
                    Status s = builder.step(slice);
                    if (s == Status.DONE) built[0] = builder.result();
                    return s;
                }

                @Override
                public java.util.function.Supplier<Object> computation() {
                    java.util.function.Supplier<Object> c = comp;
                    comp = null;
                    return c;
                }
            };
            Universe u = Universe.get();
            World w = u == null ? null : u.getDefaultWorld();
            String refused = m.submit("prefab signatures", WorkRunner.Priority.BACKGROUND, w == null ? null : w.getName(), null, job, st -> {
                if (st == Stepper.Status.DONE && built[0] != null) {
                    m.useSignatures(built[0]);
                    info("prefab signatures ready: " + built[0].size());
                    if ("1".equals(System.getProperty("halsmapper.selfTest"))) new SelfTest(m, this::info, this::provider).start();
                }
            });
            // Reading the prefabs can outlast a short run: once the mod has shut down, a refusal is no fault.
            if (refused != null && mapper == m) warn("prefab signatures not built: " + refused);
        } catch (Throwable e) {
            // Throwable: an Error on this background thread would otherwise vanish without a trace.
            getLogger().atWarning().withCause(e).log("[HalsMapper] reading prefabs failed");
        }
    }

    private void tick() {
        try {
            tick++;
            TestRunner t = testRunner;
            if (t != null) t.tick();
            Mapper m = mapper;
            if (m == null) return;
            halsmapper.hytale.world.FileStore.Batch save = null;
            long mark = m.holds.mark(), t0 = System.nanoTime();
            synchronized (m.lock) {
                long t1 = System.nanoTime();
                m.places.sweep();
                if (tick % TickingThread.TPS == 0) m.book.expire();
                if (tick % SAVE_EVERY_TICKS == 0) save = m.prepareSave();
                m.holds.held(save != null ? "the minute's save" : "the tick", t1 - t0, System.nanoTime() - t1, mark);
            }
            // Encoded and written after the lock is let go: a job stepping on a world's thread must never wait on
            // the disk (an 82 ms step at the first save, self-test 2026-11-11).
            if (save != null) {
                save.writeAll(m.files);
                synchronized (m.lock) {
                    for (WorldState s : m.worldStates()) s.surveyStore.saved();
                }
                memoryLine(m);
            }
            // Hunts tick once a second, outside the lock: they hop onto each world's thread themselves.
            if (tick % TickingThread.TPS == 0 && m.hunts != null) m.hunts.tick();
            if (tick % TickingThread.TPS == 0) refreshMarkers();
            // Whole columns where a player's view reaches, once a second (Hytale 0.8.1 loads a sphere of sections; CD-271).
            if (tick % TickingThread.TPS == 0) m.columnsTick();
            // The background survey's heartbeat, every 5 seconds (it hops onto each world's thread too).
            if (tick % (TickingThread.TPS * 5L) == 0) m.surveyTick();
        } catch (Throwable e) {
            // An exception would cancel the scheduled task for good.
            getLogger().atSevere().withCause(e).log("[HalsMapper] tick %d failed", tick);
        }
    }

    private final java.util.Map<String, String> lastMemoryLine = new java.util.HashMap<>();

    /**
     * Once a minute, with the save, when it changed: what the game holds loaded and what the survey keeps in memory,
     * per world (HM-D024's measurement: build records in memory against the game's loaded chunks).
     */
    private void memoryLine(Mapper m) {
        java.util.List<String> lines = new java.util.ArrayList<>();
        synchronized (m.lock) {
            for (WorldState s : m.worldStates()) {
                int loaded;
                try {
                    loaded = s.world.getChunkStore().getChunkIndexes().size();
                } catch (Throwable e) {
                    loaded = -1;
                }
                int players = s.world.getPlayerRefs().size();
                String line = "memory, world " + s.name + ": the game has " + loaded + " chunks loaded (" + players
                    + " player(s)); the survey keeps " + s.surveyStore.loadedCount() + " records in memory in "
                    + s.surveyStore.loadedRegions() + " regions, " + s.surveyStore.bytes() / 1024 + " KB of a "
                    + s.surveyStore.capBytes() / 1024 + " KB cap (" + s.surveyStore.count() + " known on disk); inventory "
                    + s.inventory.recordCount() + " records, " + s.inventory.estimatedBytes() / 1024 + " KB";
                if (!line.equals(lastMemoryLine.put(s.name, line))) lines.add(line);
            }
        }
        for (String l : lines) info(l);
    }

    @Override
    protected synchronized void shutdown() {
        if (ticker != null) ticker.cancel(false);
        ticker = null;
        Mapper m = mapper;
        if (m != null) {
            synchronized (m.lock) {
                m.saveAll();
            }
        }
        if (m != null) {
            synchronized (m.lock) {
                m.places.huntStarter.clear();
            }
        }
        HalsMapperApi.uninstall();
        TestRunner t = testRunner;
        if (t != null) t.shutdown();
        mapper = null;
    }
}
