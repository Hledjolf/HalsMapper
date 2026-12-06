package halsmapper.hytale;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.math.vector.Transform;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.inventory.container.ItemContainer;
import com.hypixel.hytale.server.core.modules.block.BlockModule;
import com.hypixel.hytale.server.core.modules.block.components.ItemContainerBlock;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.ParticleUtil;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.chunk.BlockOperations;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import halsmapper.core.geom.Pos;
import halsmapper.core.hunt.BlockChange;
import halsmapper.core.hunt.Hunt;
import halsmapper.core.hunt.HuntCreateJob;
import halsmapper.core.hunt.HuntEvent;
import halsmapper.core.hunt.HuntMode;
import halsmapper.core.hunt.HuntRunner;
import halsmapper.core.hunt.HuntSettings;
import halsmapper.core.markers.MarkerBook;
import halsmapper.core.markers.WorldPos;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.WorldView;
import halsmapper.hytale.work.WorkRunner;
import org.bson.BsonArray;
import org.bson.BsonBoolean;
import org.bson.BsonDocument;
import org.bson.BsonInt64;
import org.bson.BsonString;
import org.bson.BsonValue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;

import halsmapper.core.survey.AreaJob;
import halsmapper.core.survey.Survey;

/**
 * Treasure hunts in the game (design V1.2 §2, run by Hal's Mapper itself until QuestGenerator takes them, §2.8):
 * creating one as a job, placing its blocks, ticking each world's hunts with the players' positions, routing chest
 * opens and block breaks to them, and carrying out their events: messages, Easy's glow and marker, and the written
 * note (HM-006 P11: our own note item with the text in its metadata, read by our page). One runner per world,
 * saved to the world's {@code hunts.json}. Every core call holds the mapper's lock; game calls run on the world's
 * thread.
 */
public final class Hunts {
    /** Our note item (asset pack, {@code Server/Item/Items/HalsMapper/HalsMapper_Note.json}). */
    public static final String NOTE_ITEM = "HalsMapper_Note";
    /** The metadata key on the note's stack, and the page id its right-click opens. */
    public static final String META = "HalsMapper_Note";
    public static final String PAGE = "HalsMapper_Note";

    private final Mapper m;
    private final Consumer<String> warn;
    private final Map<String, HuntRunner> byWorld = new TreeMap<>();
    private final HuntSettings settings = new HuntSettings();
    private int counter;

    public Hunts(Mapper m, Consumer<String> warn) {
        this.m = m;
        this.warn = warn;
        String rules = Resources.text("halsmapper/hunt.json");
        if (rules != null) {
            try {
                settings.load(rules);
            } catch (RuntimeException e) {
                warn.accept("hunt.json couldn't be read (" + e.getMessage() + "); hunts use the built-in defaults");
            }
        }
        String marks = Resources.text("halsmapper/huntmarks.json");
        if (marks != null) {
            try {
                settings.loadMarks(marks);
            } catch (RuntimeException e) {
                warn.accept("huntmarks.json couldn't be read: " + e.getMessage());
            }
        }
    }

    public HuntSettings settings() {
        return settings;
    }

    private Path file(String world) {
        Path f = m.worldFolder(world);
        return f == null ? null : f.resolve("hunts.json");
    }

    /** The world's runner, loaded from its hunts.json on first use. Under the lock. */
    HuntRunner runner(String world) {
        HuntRunner r = byWorld.get(world);
        if (r != null) return r;
        r = new HuntRunner(settings, WorkRunner.OWNER);
        Path f = file(world);
        byte[] saved = f == null ? null : m.files.readBytes(f);
        if (saved != null) {
            try {
                int bad = r.load(new String(saved, StandardCharsets.UTF_8));
                if (bad > 0) warn.accept(bad + " hunt(s) in " + world + "'s hunts.json couldn't be read");
            } catch (RuntimeException e) {
                warn.accept(world + "'s hunts.json couldn't be read: " + e.getMessage());
            }
        }
        byWorld.put(world, r);
        return r;
    }

    /** Saves every world's hunts. Under the lock. */
    void saveAll() {
        halsmapper.hytale.world.FileStore.Batch b = new halsmapper.hytale.world.FileStore.Batch();
        saveAll(b);
        b.writeAll(m.files);
    }

    /** Every world's hunts, as text made now (under the lock), into a batch written later. */
    void saveAll(halsmapper.hytale.world.FileStore.Batch b) {
        for (Map.Entry<String, HuntRunner> e : byWorld.entrySet()) {
            Path f = file(e.getKey());
            if (f != null) b.add(f, e.getValue().toJson().getBytes(StandardCharsets.UTF_8));
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // Create, cancel, reseed
    // ---------------------------------------------------------------------------------------------------

    /** What a hunt start asks for: {@code /hm hunt create}, or an outside owner (a quest instance, HM-D026). */
    public static final class Spec {
        public UUID hunter;
        public Pos start;
        public HuntMode mode = HuntMode.EASY;
        /** Null = the mode's default. */
        public String style;
        /** Null = the mode's farthest distance (capped by the survey's area). */
        public Integer radius;
        /** The outside owner's key; null for the command. One hunt per key. */
        public String owner;
        /** When set, this node is the site (the end of a route the owner already chose). */
        public String siteId;
    }

    /** How a start ended: the hunt, or why not (a {@code cmd.hunt.why.*} key suffix). On the world's thread. */
    public static final class Outcome {
        public final Hunt hunt;
        public final String failure;
        /** True when an owner's hunt already existed and was returned as it was. */
        public final boolean existing;

        Outcome(Hunt hunt, String failure, boolean existing) {
            this.hunt = hunt;
            this.failure = failure;
            this.existing = existing;
        }

        public boolean ok() {
            return hunt != null;
        }
    }

    /**
     * Starts creating a hunt for {@code hunter} from {@code start}; {@code say} gets the outcome (on the world's
     * thread). Returns null when the job was accepted, else why not.
     */
    public String create(World w, UUID hunter, Pos start, HuntMode mode, String style, Integer radius, Consumer<String> say) {
        Spec sp = new Spec();
        sp.hunter = hunter;
        sp.start = start;
        sp.mode = mode;
        sp.style = style;
        sp.radius = radius;
        return start(w, sp, o -> {
            if (!o.ok()) {
                say.accept(m.lang.get("cmd.hunt.failed", "why", m.lang.get("cmd.hunt.why." + (o.failure == null ? "other" : o.failure))));
                return;
            }
            Hunt h = o.hunt;
            if (h.mode == HuntMode.MEDIUM) {
                // Medium: the chest's X, Y, Z and nothing else (V1.2 §2.6).
                halsmapper.core.hunt.BlockChange chest = h.change("chest");
                Pos at = chest != null ? chest.pos : h.sitePos;
                say.accept(m.lang.get("cmd.hunt.createdCoords", "id", h.id, "x", at.x, "y", at.y, "z", at.z));
                return;
            }
            say.accept(m.lang.get("cmd.hunt.created", "id", h.id, "mode", h.mode.id(), "checkpoints", h.checkpoints.size()));
            if (h.notice != null) say.accept(m.lang.get("cmd.hunt.notice", "notice", h.notice));
        });
    }

    /**
     * Creates, places and starts a hunt (V1.2 §2): the site, the chest and its mark, the note, Easy's marker.
     * {@code done} gets the outcome on the world's thread. An owner's second start returns its first hunt unchanged,
     * at once. Returns null when the work was accepted, else why not. This is what a contract call (HM-D027's
     * {@code placeTreasure}) will wrap.
     */
    public String start(World w, Spec sp, Consumer<Outcome> done) {
        SurveyedHunt job;
        String id;
        synchronized (m.lock) {
            WorldState ws = m.world(w.getName());
            if (ws == null) return m.lang.get("cmd.noWorld");
            Hunt had = sp.owner == null ? null : runner(w.getName()).byOwner(sp.owner);
            if (had != null) {
                done.accept(new Outcome(had, null, true));
                return null;
            }
            id = "h" + Long.toString(System.currentTimeMillis(), 36) + (counter++);
            HuntCreateJob.Request req = new HuntCreateJob.Request();
            req.id = id;
            req.world = w.getName();
            req.player = sp.hunter.toString();
            req.start = sp.start;
            req.mode = sp.mode;
            req.style = sp.style;
            req.owner = sp.owner;
            req.siteId = sp.siteId;
            req.nowMs = System.currentTimeMillis();
            // The hunt's area (V1.2 §2.1): the mode's farthest distance, or the operator's radius, never more than
            // the survey's area cap (HM-012); the core clamps the mode's distances to it and says so.
            HuntSettings s = settings.copy();
            int want = sp.radius != null ? sp.radius : s.rule(sp.mode).maxDistance;
            s.radius = m.surveys.forWorld(w.getName()) != null ? Math.min(want, m.settings.surveySearchRadius) : want;
            req.settings = s;
            req.surface = ws.surface();
            Survey sv = m.surveys.forWorld(w.getName());
            if (sv != null) {
                // The hunt's area from the survey (V1.1 §2.9): cached when surveyed, else surveyed first.
                int r = req.settings.radius;
                job = new SurveyedHunt(AreaJob.around(sv, sp.start.x, sp.start.z, r, m.surveys.noWorkers()), ws, req);
            } else {
                job = new SurveyedHunt(null, ws, req);
            }
        }
        return m.submit("hunt " + id, WorkRunner.Priority.NORMAL, w.getName(), sp.hunter.toString(), job, st -> {
            if (st != Stepper.Status.DONE) {
                String why;
                synchronized (m.lock) {
                    why = job.failure();
                    for (String line : job.placeLog()) warn.accept("hunt " + id + ": no chest spot at " + line);
                }
                done.accept(new Outcome(null, why == null ? "other" : why, false));
                return;
            }
            Hunt h;
            synchronized (m.lock) {
                h = job.hunt();
            }
            // The job's done-callback runs on the world's thread.
            startPlaced(w, h);
            if (sp.owner == null) endOlder(w, h);
            done.accept(new Outcome(h, null, false));
        });
    }

    /**
     * One standalone hunt per player (2026-11-15: a hunt left active from an earlier session put a second "Treasure
     * hunt" marker on the map). When {@code /hm hunt create} places a new one, the player's older active standalone
     * hunts are cancelled: their untouched chests, marks and markers go. Owners' hunts (quests) are left alone.
     */
    private void endOlder(World w, Hunt newest) {
        List<String> old = new ArrayList<>();
        synchronized (m.lock) {
            for (Hunt o : runner(w.getName()).hunts()) {
                if (o != newest && o.owner == null && o.status == Hunt.Status.ACTIVE && o.player.equals(newest.player)) old.add(o.id);
            }
        }
        for (String id : old) cancel(w, id);
    }

    /**
     * Clears an outside owner's hunt (V1.2 §2.7: the chest if untouched, the floor, the mark, the marker), as when
     * its quest ends, is abandoned or reset (HM-D027's {@code clearTreasure}). On the world's thread. False when the
     * owner has no hunt here.
     */
    public boolean clearFor(World w, String owner) {
        Hunt h;
        synchronized (m.lock) {
            if (!byWorld.containsKey(w.getName())) return false;
            h = runner(w.getName()).byOwner(owner);
        }
        return h != null && cancel(w, h.id);
    }

    /** Places a created hunt's blocks and starts it (note, Easy's first marker). On the world's thread. */
    void startPlaced(World w, Hunt h) {
        apply(w, h.changes);
        h.filled = false;
        List<HuntEvent> events;
        synchronized (m.lock) {
            events = runner(w.getName()).start(h, System.currentTimeMillis());
            saveAll();
        }
        handle(w, events);
    }

    /** Cancels a hunt and restores its blocks (V1.2 §2.7). On the world's thread. Returns false when unknown. */
    public boolean cancel(World w, String id) {
        List<BlockChange> undo;
        Hunt h;
        synchronized (m.lock) {
            HuntRunner r = runner(w.getName());
            h = r.hunt(id);
            if (h == null) return false;
            undo = r.remove(id);
            m.book.removeByOwner(h.markerOwner(WorkRunner.OWNER));
            saveAll();
        }
        apply(w, undo);
        return true;
    }

    /** Hunts in the world, for {@code /hm hunt list}. */
    public List<Hunt> list(World w) {
        synchronized (m.lock) {
            return new ArrayList<>(runner(w.getName()).hunts());
        }
    }

    public Hunt hunt(World w, String id) {
        synchronized (m.lock) {
            return runner(w.getName()).hunt(id);
        }
    }

    /** Gives the hunter a fresh copy of their newest active hunt's note ({@code /hm hunt next}). */
    public boolean giveNote(World w, UUID player) {
        Hunt latest = null;
        Map<String, Object> meta;
        synchronized (m.lock) {
            for (Hunt h : runner(w.getName()).huntsOf(player.toString())) {
                if (h.status == Hunt.Status.ACTIVE && (latest == null || h.createdMs > latest.createdMs)) latest = h;
            }
            if (latest == null || latest.note == null) return false;
            meta = latest.note.metadata(latest.id, latest.checkpoints, latest.reached);
        }
        writeNote(w, player, latest.id, meta, true);
        return true;
    }

    // ---------------------------------------------------------------------------------------------------
    // Ticks and game events
    // ---------------------------------------------------------------------------------------------------

    /** Once a second from the plugin's ticker: each world with hunts gets a tick on its own thread. */
    public void tick() {
        List<String> worlds;
        synchronized (m.lock) {
            worlds = new ArrayList<>();
            for (Map.Entry<String, HuntRunner> e : byWorld.entrySet()) {
                for (Hunt h : e.getValue().hunts()) {
                    if (h.status == Hunt.Status.ACTIVE) {
                        worlds.add(e.getKey());
                        break;
                    }
                }
            }
        }
        Universe u = Universe.get();
        if (u == null) return;
        for (String name : worlds) {
            World w = u.getWorld(name);
            if (w != null) w.execute(() -> tickWorld(w));
        }
    }

    /**
     * Puts the template's items into each active hunt's chest that hasn't had them yet (V1.2 §2.2; playtest
     * 2026-11-12: the chest was empty). A chest's container exists only while its chunk ticks, near a player
     * (B-containers B7), so this runs every hunt tick until it works. On the world's thread.
     */
    void retryFills(World w) {
        List<Hunt> todo = new ArrayList<>();
        synchronized (m.lock) {
            if (!byWorld.containsKey(w.getName())) return;
            for (Hunt h : runner(w.getName()).hunts()) {
                if (!h.filled && h.status == Hunt.Status.ACTIVE && !h.touched && h.change("chest") != null) todo.add(h);
            }
        }
        boolean any = false;
        for (Hunt h : todo) {
            Pos at = h.change("chest").pos;
            ItemContainer c = containerAt(w, at);
            if (c == null) continue;
            for (HuntSettings.Item it : settings.contents(h.mode)) {
                try {
                    var r = c.addItemStack(new ItemStack(it.id, it.count));
                    if (!r.succeeded()) warn.accept("hunt chest at " + at + " refused " + it);
                } catch (RuntimeException e) {
                    warn.accept("hunt chest at " + at + ": " + it + " isn't an item (" + e.getMessage() + ")");
                }
            }
            synchronized (m.lock) {
                h.filled = true;
            }
            any = true;
        }
        if (any) {
            synchronized (m.lock) {
                saveAll();
            }
        }
    }

    /** The live container at a block, or null (not a container, or its chunk isn't ticking). */
    private static ItemContainer containerAt(World w, Pos p) {
        Ref<ChunkStore> ref = BlockModule.getBlockEntity(w, p.x, p.y, p.z);
        ItemContainerBlock b = ref == null ? null : w.getChunkStore().getStore().getComponent(ref, ItemContainerBlock.getComponentType());
        return b == null ? null : b.getItemContainer();
    }

    /** Items in the container at a spot, for the self-test; -1 when there's no container. On the world's thread. */
    int itemsAt(World w, Pos p) {
        ItemContainer c = containerAt(w, p);
        if (c == null) return -1;
        int n = 0;
        for (short i = 0; i < c.getCapacity(); i++) {
            ItemStack s = c.getItemStack(i);
            if (s != null && !s.isEmpty()) n += s.getQuantity();
        }
        return n;
    }

    private void tickWorld(World w) {
        retryFills(w);
        Map<String, Pos> players = new LinkedHashMap<>();
        for (PlayerRef p : Universe.get().getPlayers()) {
            if (p.getWorldUuid() == null || !p.getWorldUuid().equals(w.getWorldConfig().getUuid())) continue;
            Transform t = p.getTransform();
            if (t == null || t.getPosition() == null) continue;
            players.put(p.getUuid().toString(), new Pos((int) Math.floor(t.getPosition().x), (int) Math.floor(t.getPosition().y),
                (int) Math.floor(t.getPosition().z)));
        }
        List<HuntEvent> events;
        synchronized (m.lock) {
            events = runner(w.getName()).tick(System.currentTimeMillis(), players);
        }
        handle(w, events);
    }

    /** A player used a block (opened a chest). On the world's thread. */
    void containerOpened(World w, Pos at, UUID player) {
        List<HuntEvent> events;
        synchronized (m.lock) {
            if (!byWorld.containsKey(w.getName())) return;
            events = runner(w.getName()).containerOpened(at, player == null ? null : player.toString());
        }
        handle(w, events);
    }

    /** A player broke a block (the floor over a buried chest). On the world's thread. */
    void blockBroken(World w, Pos at, UUID player) {
        List<HuntEvent> events;
        synchronized (m.lock) {
            if (!byWorld.containsKey(w.getName())) return;
            events = runner(w.getName()).blockBroken(at, player == null ? null : player.toString());
        }
        handle(w, events);
    }

    private void handle(World w, List<HuntEvent> events) {
        if (events.isEmpty()) return;
        boolean save = false;
        for (HuntEvent e : events) {
            PlayerRef hunter = e.player == null ? null : Universe.get().getPlayer(UUID.fromString(e.player));
            switch (e.type) {
                case CHECKPOINT:
                    if (e.visible) tell(hunter, "cmd.hunt.checkpoint", "n", e.index + 1);
                    save = true;
                    break;
                case GLOW:
                    glow(w, hunter, e.pos);
                    break;
                case MARKER_ADD:
                    marker(w, e);
                    break;
                case MARKER_REMOVE:
                    synchronized (m.lock) {
                        m.book.removeByOwner(e.owner);
                    }
                    break;
                case NOTE_UPDATE:
                    if (e.player != null) writeNote(w, UUID.fromString(e.player), e.hunt, e.note, false);
                    break;
                case FOUND:
                    tell(hunter, "cmd.hunt.found");
                    save = true;
                    break;
                case TAKEN:
                    tell(hunter, "cmd.hunt.taken");
                    save = true;
                    break;
                default:
                    break;
            }
        }
        if (save) {
            synchronized (m.lock) {
                saveAll();
            }
        }
    }

    private void tell(PlayerRef p, String key, Object... args) {
        if (p != null) p.sendMessage(Message.raw(m.lang.get(key, args)));
    }

    /** Easy's glow, seen by the hunter only (HM-006 P10). */
    private void glow(World w, PlayerRef hunter, Pos at) {
        if (hunter == null || at == null || hunter.getReference() == null) return;
        Store<EntityStore> store = w.getEntityStore().getStore();
        List<Ref<EntityStore>> viewers = List.of(hunter.getReference());
        // The effect has no end of its own, and the short forms give it none: each resend left another beam (QG-085). So it
        // lasts until just after the next one.
        ParticleUtil.spawnParticleEffect(settings.glow, at.x + 0.5, at.y + 0.5, at.z + 0.5, 0f, 0f, 0f, 1f, null, null, viewers, store,
            settings.glowEveryMs / 1000f + 0.5f);
    }

    private void marker(World w, HuntEvent e) {
        if (e.pos == null || e.owner == null) return;
        MarkerBook.Spec s = new MarkerBook.Spec();
        s.owner = e.owner;
        s.modId = WorkRunner.OWNER;
        s.pos = WorldPos.of(w.getName(), e.pos);
        s.label = m.lang.get("cmd.hunt.markerLabel");
        s.icon = "quest";
        s.players.add(e.player);
        s.source = "quest";
        synchronized (m.lock) {
            MarkerBook.Outcome o = m.book.add(s);
            if (!o.ok) warn.accept("hunt marker refused: " + o.reason + " " + o.field);
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // Blocks and the note
    // ---------------------------------------------------------------------------------------------------

    /** Sets each change's block (by key; air when the key is null). On the world's thread. */
    void apply(World w, List<BlockChange> changes) {
        ChunkStore cs = w.getChunkStore();
        var map = BlockType.getAssetMap();
        for (BlockChange c : changes) {
            String key = c.key == null ? BlockType.EMPTY_KEY : c.key;
            BlockType t = BlockType.fromString(key);
            int id = map.getIndex(key);
            if (t == null || id < 0) {
                warn.accept("hunt block " + key + " doesn't exist; skipped at " + c.pos);
                continue;
            }
            var sec = cs.getChunkSectionReferenceAtBlock(c.pos.x, c.pos.y, c.pos.z);
            if (sec == null || !BlockOperations.setBlock(cs, sec, c.pos.x, c.pos.y, c.pos.z, id, t, 0, 0, 0)) {
                warn.accept("hunt block " + key + " couldn't be set at " + c.pos + " (chunk not loaded?)");
            }
        }
    }

    /**
     * Rewrites the hunter's note for this hunt wherever it is in their inventory; gives one when they have none (or
     * when {@code always}). On the world's thread.
     */
    // Deprecated in 0.7.6 but working (HM-006 P11): Inventory.getCombinedHotbarFirst (its replacement, the
    // InventoryComponent per section, isn't settled yet) and ItemStack.getMetadata (the codec-typed getters need a
    // codec for a plain document). Revisit when the game drops them.
    @SuppressWarnings({"removal", "deprecation"})
    void writeNote(World w, UUID player, String huntId, Map<String, Object> meta, boolean always) {
        PlayerRef p = Universe.get().getPlayer(player);
        if (p == null || p.getReference() == null) return;
        Ref<EntityStore> ref = p.getReference();
        Store<EntityStore> store = w.getEntityStore().getStore();
        Player pl = store.getComponent(ref, Player.getComponentType());
        if (pl == null) return;
        BsonDocument doc = (BsonDocument) bson(meta);
        boolean found = false;
        ItemContainer inv = pl.getInventory() == null ? null : pl.getInventory().getCombinedHotbarFirst();
        if (inv != null) {
            for (short i = 0; i < inv.getCapacity(); i++) {
                ItemStack s = inv.getItemStack(i);
                if (s == null || !NOTE_ITEM.equals(s.getItemId())) continue;
                BsonDocument md = s.getMetadata();
                BsonValue v = md == null ? null : md.get(META);
                if (v == null || !v.isDocument() || !v.asDocument().containsKey("hunt")
                    || !huntId.equals(v.asDocument().getString("hunt").getValue())) continue;
                inv.setItemStackForSlot(i, s.withMetadata(META, doc));
                found = true;
            }
        }
        if (!found || always) Player.giveItem(new ItemStack(NOTE_ITEM, 1).withMetadata(META, doc), ref, store);
    }

    /** JSON values (core's maps and lists) to BSON for item metadata. */
    static BsonValue bson(Object v) {
        if (v instanceof Map) {
            BsonDocument d = new BsonDocument();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) d.put(String.valueOf(e.getKey()), bson(e.getValue()));
            return d;
        }
        if (v instanceof List) {
            BsonArray a = new BsonArray();
            for (Object o : (List<?>) v) a.add(bson(o));
            return a;
        }
        if (v instanceof Boolean) return BsonBoolean.valueOf((Boolean) v);
        if (v instanceof Number) return new BsonInt64(((Number) v).longValue());
        return new BsonString(v == null ? "" : String.valueOf(v));
    }

    /**
     * A hunt made on the survey's graph (V1.1 §2.9, §10's "under 1 s on surveyed ground"): the area's graph first
     * (from the cache, or surveyed and stitched, on workers), then the hunt on that graph. Without a survey, the hunt
     * job analyzes its own area as before.
     */
    private final class SurveyedHunt implements Stepper {
        private final AreaJob area;
        private final WorldState ws;
        private final HuntCreateJob.Request req;
        private HuntCreateJob job;
        private String failure;

        SurveyedHunt(AreaJob area, WorldState ws, HuntCreateJob.Request req) {
            this.area = area;
            this.ws = ws;
            this.req = req;
            if (area == null) job = new HuntCreateJob(ws.chunks, m.networkParams, m.lang, req);
        }

        @Override
        public Status step(halsmapper.core.work.Slice slice) {
            if (job == null) {
                Status s = area.step(slice);
                if (s == Status.FAILED) {
                    failure = area.failure();
                    return s;
                }
                if (s != Status.DONE) return s;
                job = new HuntCreateJob(ws.chunks, area.network(), m.lang, req);
            }
            return job.step(slice);
        }

        @Override
        public java.util.function.Supplier<Object> computation() {
            return job == null ? area.computation() : job.computation();
        }

        @Override
        public String failure() {
            return failure != null ? failure : job == null ? null : job.failure();
        }

        Hunt hunt() {
            return job == null ? null : job.hunt();
        }

        List<String> placeLog() {
            return job == null ? List.of() : job.placeLog;
        }
    }
}
