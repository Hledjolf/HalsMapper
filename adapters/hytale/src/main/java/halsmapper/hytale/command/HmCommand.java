package halsmapper.hytale.command;

import com.hypixel.hytale.math.vector.Transform;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.NameMatching;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.CommandSender;
import com.hypixel.hytale.server.core.command.system.ParseResult;
import com.hypixel.hytale.server.core.command.system.ParserContext;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractAsyncCommand;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import halsmapper.core.hunt.Hunt;
import halsmapper.core.hunt.HuntMode;
import halsmapper.hytale.Hunts;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import halsmapper.core.dnc.BaselineFallback;
import halsmapper.core.dnc.ChangeReport;
import halsmapper.core.dnc.DncJob;
import halsmapper.core.dnc.DncJobs;
import halsmapper.core.dnc.DncSettings;
import halsmapper.core.find.FinderJob;
import halsmapper.core.find.FinderKind;
import halsmapper.core.find.FinderQuery;
import halsmapper.core.find.FinderRow;
import halsmapper.core.find.MobFinder;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.markers.Marker;
import halsmapper.core.markers.MarkerBook;
import halsmapper.core.markers.WorldPos;
import halsmapper.core.network.Network;
import halsmapper.core.network.NetworkParams;
import halsmapper.core.network.Node;
import halsmapper.core.network.VoidAnalysis;
import halsmapper.core.path.GnaExport;
import halsmapper.core.places.WalkRoute;
import halsmapper.core.places.Answer;
import halsmapper.core.places.ModPlaces;
import halsmapper.core.scan.Clock;
import halsmapper.core.scan.ScanJob;
import halsmapper.core.scan.ScanRequest;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.WorldView;
import halsmapper.hytale.Mapper;
import halsmapper.hytale.Permissions;
import halsmapper.hytale.Resources;
import halsmapper.hytale.WorldState;
import halsmapper.hytale.work.WorkRunner;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * {@code /hm}: finders, markers, change reports, "describe here", routes, the network export and scan status, in
 * chat (design V1.0 §3–§7, V1.1 §3, §6). Operators ({@code halsmapper.op}) may use everything; Creative-mode players
 * the parts the operator leaves on (README §7); anyone else gets a refusal. Everything runs on the player's world
 * thread, and long work goes to the work slicer; results come back as chat lines.
 *
 * <p>(probe P9) Whether a command can be hidden from players who may not use it: until the probe says, it's
 * registered for everyone and refuses politely. The Survey page (V1.0 §5) isn't built yet: chat lines stand in.
 */
public final class HmCommand extends AbstractAsyncCommand {
    public static final String NAME = "hm";
    static final String SELF = "Hledjolf:HalsMapper";
    static final int MAX_LINES = 12;
    static final long FINDER_WAIT_MS = 15_000;

    private final Supplier<Mapper> mapper;
    private final DncJobs dncJobs = new DncJobs();
    private static final ThreadLocal<String> RAW = new ThreadLocal<>();

    public HmCommand(Supplier<Mapper> mapper) {
        super(NAME, "Hal's Mapper: finders, markers, changes, routes. /hm help");
        this.mapper = mapper;
        setAllowsExtraArguments(true);
        requireNoPermission();
    }

    @Override
    public CompletableFuture<Void> acceptCall(CommandSender sender, ParserContext parser, ParseResult result) {
        RAW.set(parser.getRawInput());
        try {
            return super.acceptCall(sender, parser, result);
        } finally {
            RAW.remove();
        }
    }

    /** Who's asking, read on their world's thread. */
    static final class Caller {
        PlayerRef ref;
        UUID id;
        World world;
        Pos pos;
        boolean op;
        boolean creative;
        Lang lang;
        /** Who typed it, for running another command as them (the Treasure Hunt quest's start). */
        com.hypixel.hytale.server.core.command.system.CommandSender sender;
        /**
         * Completes once everything the command answers has been told, so a caller that records what a player is told
         * until the command's future completes (CommandDeck's plan Runs) gets the late answers too (CD-358).
         */
        final CompletableFuture<Void> answered = new CompletableFuture<>();
        /** Answers still to come: the handler itself, and each job or delayed task it started. */
        private final java.util.concurrent.atomic.AtomicInteger waiting = new java.util.concurrent.atomic.AtomicInteger(1);

        /** Something will answer later; pair each call with one {@link #answeredOne()}. */
        void later() {
            waiting.incrementAndGet();
        }

        /** One of the answers has been told (or given up on). */
        void answeredOne() {
            if (waiting.decrementAndGet() <= 0) answered.complete(null);
        }

        void say(String line) {
            if (ref != null) ref.sendMessage(Message.raw(line));
        }

        /** A line from the language files ({@code cmd.*}, lang/en-US/commands.json). */
        void tell(String key, Object... args) {
            say(lang.get(key, args));
        }
    }

    @Override
    protected CompletableFuture<Void> executeAsync(CommandContext context) {
        String raw = RAW.get();
        List<String> words = Args.split(raw != null ? raw : context.getInputString());
        Mapper m = mapper.get();
        if (m == null) {
            context.sendMessage(Message.raw("Hal's Mapper is still starting."));
            return CompletableFuture.completedFuture(null);
        }
        if (!context.isPlayer()) {
            context.sendMessage(Message.raw(m.lang.get("cmd.notPlayer")));
            return CompletableFuture.completedFuture(null);
        }
        UUID id = context.sender().getUuid();
        PlayerRef ref = Universe.get().getPlayer(id);
        World world = ref == null || ref.getWorldUuid() == null ? null : Universe.get().getWorld(ref.getWorldUuid());
        if (world == null) {
            context.sendMessage(Message.raw(m.lang.get("cmd.noWorld")));
            return CompletableFuture.completedFuture(null);
        }
        Caller c = new Caller();
        // A command's future shouldn't outlive CommandDeck's 10 s wait: past it, the command counts as answered.
        halsmapper.hytale.world.GameWork.scheduler().schedule(() -> c.answered.complete(null), ANSWER_WITHIN_MS,
            java.util.concurrent.TimeUnit.MILLISECONDS);
        world.execute(() -> {
            c.ref = ref;
            c.id = id;
            c.world = world;
            c.lang = m.lang;
            c.sender = context.sender();
            Transform t = ref.getTransform();
            c.pos = t == null || t.getPosition() == null ? new Pos(0, 0, 0)
                : new Pos((int) Math.floor(t.getPosition().x), (int) Math.floor(t.getPosition().y), (int) Math.floor(t.getPosition().z));
            c.op = Permissions.isOperator(id);
            c.creative = Permissions.isCreative(ref);
            try {
                handle(m, c, words);
            } catch (RuntimeException e) {
                c.tell("cmd.failed", "why", e.getMessage());
            } finally {
                c.answeredOne();
            }
        });
        return c.answered;
    }

    /** How long a command's future waits for its late answers at most (CommandDeck waits 10 s by default). */
    static final long ANSWER_WITHIN_MS = 9_500;

    private boolean allowed(Mapper m, Caller c, String sub) {
        if (c.op) return true;
        if (!c.creative) return false;
        switch (sub) {
            case "find": return m.settings.creativeFind;
            case "describe": return m.settings.creativeDescribe;
            case "changes": return m.settings.creativeChanges;
            case "mark": return m.settings.creativeMarkers;
            default: return false;
        }
    }

    void handle(Mapper m, Caller c, List<String> words) {
        String sub = words.isEmpty() ? "help" : words.get(0).toLowerCase(Locale.ROOT);
        // 1.0.1 (HM-D059): the quest is the "Treasure Map", so /hm treasure; /hm hunt stays as the same command.
        if (sub.equals("treasure")) sub = "hunt";
        if (!sub.equals("help") && !allowed(m, c, sub)) {
            c.tell("cmd.notHere", "sub", sub);
            return;
        }
        switch (sub) {
            case "find": find(m, c, words); return;
            case "mark": mark(m, c, words); return;
            case "changes": changes(m, c, words); return;
            case "describe": describe(m, c); return;
            case "route": route(m, c, words); return;
            case "network": network(m, c, words); return;
            case "scan": scan(m, c, words); return;
            case "census": census(m, c, words); return;
            case "landmarks": landmarks(m, c, words); return;
            case "generator": generator(m, c, words); return;
            case "hunt": hunt(m, c, words); return;
            case "map": MapCommand.run(this, m, c, words); return;
            default: help(m, c);
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // hunt (operators; V1.2 §2.4)
    // ---------------------------------------------------------------------------------------------------

    private void hunt(Mapper m, Caller c, List<String> words) {
        Hunts hunts = m.hunts;
        if (hunts == null) return;
        String sub = words.size() > 1 ? words.get(1).toLowerCase(Locale.ROOT) : "create";
        // "/hm hunt", "/hm hunt easy", "/hm hunt <player> medium": the same as "/hm hunt create ..." (2026-11-19).
        if (!List.of("create", "list", "cancel", "reseed", "next").contains(sub)) {
            words = new java.util.ArrayList<>(words);
            words.add(1, "create");
            sub = "create";
        }
        switch (sub) {
            case "create": {
                PlayerRef target = c.ref;
                HuntMode mode = HuntMode.EASY;
                String style = null;
                Integer radius = null;
                boolean test = false;
                for (int i = 2; i < words.size(); i++) {
                    String w = words.get(i);
                    String lw = w.toLowerCase(Locale.ROOT);
                    Integer n = Args.number(w);
                    if (lw.equals("--test")) {
                        test = true;
                    } else if (HuntMode.byId(lw) != null) {
                        mode = HuntMode.byId(lw);
                    } else if (lw.equals("detailed") || lw.equals("terse") || lw.equals("riddle")) {
                        style = lw;
                    } else if (n != null) {
                        radius = Math.max(32, Math.min(n, 512));
                    } else {
                        PlayerRef p = Universe.get().getPlayerByUsername(w, NameMatching.EXACT_IGNORE_CASE);
                        if (p == null) {
                            c.tell("cmd.mark.noPlayer", "name", w);
                            return;
                        }
                        target = p;
                    }
                }
                // Hard is shown, greyed, and runs only with --test for development (V1.2 §2.6, HM-D031).
                if (mode == HuntMode.HARD && !test) {
                    c.tell("cmd.hunt.future", "mode", mode.id());
                    return;
                }
                // 2026-11-19: the Treasure Hunt players get is the Quest Generator's quest, in the Quest Log.
                // /hm hunt starts it, as an operator would with /quest start; without the Quest Generator it says so.
                // The standalone hunt stays for development only (--test).
                if (!test) {
                    // Contract 1.1, section 6c (HM-D062): a registered hunt starter goes first.
                    if (startByStarter(m, c, target, mode == HuntMode.MEDIUM ? "medium" : "easy")) return;
                    if (!questGeneratorLoaded()) {
                        c.tell("cmd.hunt.needsQuestGenerator");
                        return;
                    }
                    String questMode = mode == HuntMode.MEDIUM ? "medium" : "easy";
                    c.tell("cmd.hunt.quest", "mode", questMode, "player", target.getUsername());
                    com.hypixel.hytale.server.core.command.system.CommandManager.get().handleCommand(c.sender,
                        "quest start " + TREASURE_HUNT_QUEST + " " + target.getUsername() + " " + questMode);
                    return;
                }
                Pos start = c.pos;
                if (target != c.ref) {
                    Transform t = target.getTransform();
                    if (t == null || t.getPosition() == null || !c.world.getWorldConfig().getUuid().equals(target.getWorldUuid())) {
                        c.tell("cmd.hunt.elsewhere");
                        return;
                    }
                    start = new Pos((int) Math.floor(t.getPosition().x), (int) Math.floor(t.getPosition().y), (int) Math.floor(t.getPosition().z));
                }
                c.tell("cmd.hunt.creating", "mode", mode.id());
                String refused = hunts.create(c.world, target.getUuid(), start, mode, style, radius, c::say);
                if (refused != null) c.say(refused);
                return;
            }
            case "list": {
                List<Hunt> list = hunts.list(c.world);
                if (list.isEmpty()) {
                    c.tell("cmd.hunt.none");
                    return;
                }
                for (Hunt h : list) {
                    PlayerRef p = h.player == null ? null : Universe.get().getPlayer(UUID.fromString(h.player));
                    c.tell("cmd.hunt.row", "id", h.id, "status", h.status.name().toLowerCase(Locale.ROOT), "mode", h.mode.id(),
                        "player", p == null ? h.player : p.getUsername(), "reached", h.reached, "checkpoints", h.checkpoints.size());
                }
                return;
            }
            case "cancel": {
                if (words.size() < 3) {
                    c.tell("cmd.hunt.usage");
                    return;
                }
                if (hunts.cancel(c.world, words.get(2))) c.tell("cmd.hunt.cancelled", "id", words.get(2)); else c.tell("cmd.hunt.unknown", "id", words.get(2));
                return;
            }
            case "reseed": {
                if (words.size() < 3) {
                    c.tell("cmd.hunt.usage");
                    return;
                }
                Hunt h = hunts.hunt(c.world, words.get(2));
                if (h == null) {
                    c.tell("cmd.hunt.unknown", "id", words.get(2));
                    return;
                }
                hunts.cancel(c.world, h.id);
                c.tell("cmd.hunt.creating", "mode", h.mode.id());
                String refused = hunts.create(c.world, UUID.fromString(h.player), h.start, h.mode, h.style, null, c::say);
                if (refused != null) c.say(refused);
                return;
            }
            case "next": {
                if (!hunts.giveNote(c.world, c.id)) c.tell("cmd.hunt.noNote");
                return;
            }
            default:
                c.tell("cmd.hunt.usage");
        }
    }

    /** The Treasure Hunt quest, shipped in this jar for the Quest Generator. */
    public static final String TREASURE_HUNT_QUEST = "Hledjolf:HalsMapper/treasure-hunt";

    /**
     * Starts the Treasure Map for a player with no one at a command line (the bookshelf's folded map): the registered hunt
     * starter first, else QuestGenerator's {@code quest start} from the console. Null when it started, else why not.
     */
    public static String startTreasureMap(Mapper m, String playerUuid, String mode) {
        com.hypixel.hytale.server.core.universe.PlayerRef p;
        try {
            p = com.hypixel.hytale.server.core.universe.Universe.get().getPlayer(java.util.UUID.fromString(playerUuid));
        } catch (IllegalArgumentException e) {
            p = null;
        }
        if (p == null) return "that player isn't online";
        hledjolf.halsmapper.api.HuntStarter s;
        synchronized (m.lock) {
            String o = m.places.huntStarter.owner();
            if (o != null && !pluginEnabled(o)) m.places.huntStarter.dropOwner(o);
            Object held = m.places.huntStarter.get();
            s = held instanceof hledjolf.halsmapper.api.HuntStarter ? (hledjolf.halsmapper.api.HuntStarter) held : null;
        }
        if (s != null) {
            try {
                hledjolf.halsmapper.api.StartResult r = s.startHunt(playerUuid, mode);
                if (r != null && r.started()) return null;
                return r != null && r.message() != null && !r.message().isEmpty() ? r.message() : "the Treasure Map didn't start";
            } catch (RuntimeException | LinkageError e) {
                m.places.log.accept("the hunt starter threw " + e);
                return "the Treasure Map didn't start";
            }
        }
        if (!questGeneratorLoaded()) return "the Treasure Map needs the Quest Generator";
        com.hypixel.hytale.server.core.command.system.CommandManager.get().handleCommand(
            com.hypixel.hytale.server.core.console.ConsoleSender.INSTANCE, "quest start " + TREASURE_HUNT_QUEST + " " + p.getUsername() + " " + mode);
        return null;
    }

    /** A starter that takes longer than this counts as not started (contract 1.1, section 6c). */
    static final long STARTER_LIMIT_MS = 1000;

    /**
     * Starts the Treasure Map through the registered hunt starter (contract 1.1, section 6c). False when there's none,
     * so the caller falls back to QuestGenerator's {@code quest start}. A starter whose mod Hytale reports as no
     * longer enabled is dropped first. One that throws or takes over a second counts as not started, and stays.
     */
    private boolean startByStarter(Mapper m, Caller c, PlayerRef target, String mode) {
        hledjolf.halsmapper.api.HuntStarter s;
        String owner;
        synchronized (m.lock) {
            String o = m.places.huntStarter.owner();
            if (o != null && !pluginEnabled(o)) m.places.huntStarter.dropOwner(o);
            Object held = m.places.huntStarter.get();
            s = held instanceof hledjolf.halsmapper.api.HuntStarter ? (hledjolf.halsmapper.api.HuntStarter) held : null;
            owner = m.places.huntStarter.owner();
        }
        if (s == null) return false;
        long t0 = System.nanoTime();
        hledjolf.halsmapper.api.StartResult r;
        try {
            r = s.startHunt(target.getUuid().toString(), mode);
        } catch (RuntimeException | LinkageError e) {
            m.places.log.accept("the hunt starter from " + owner + " threw " + e);
            c.tell("cmd.hunt.starterFailed");
            return true;
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        if (ms > STARTER_LIMIT_MS) {
            m.places.log.accept("the hunt starter from " + owner + " took " + ms + " ms, over " + STARTER_LIMIT_MS);
            c.tell("cmd.hunt.starterFailed");
            return true;
        }
        if (r == null || !r.started()) {
            if (r != null && r.message() != null && !r.message().isEmpty()) c.say(r.message());
            else c.tell("cmd.hunt.starterFailed");
            return true;
        }
        if (r.message() != null && !r.message().isEmpty()) c.say(r.message());
        else c.tell("cmd.hunt.started", "player", target.getUsername());
        return true;
    }

    /** False when Hytale reports the plugin {@code id} ("Group:Name") loaded but not enabled; true when it can't tell. */
    static boolean pluginEnabled(String id) {
        try {
            com.hypixel.hytale.server.core.plugin.PluginBase p = com.hypixel.hytale.server.core.plugin.PluginManager.get()
                .getPlugin(com.hypixel.hytale.common.plugin.PluginIdentifier.fromString(id));
            return p == null || p.isEnabled();
        } catch (RuntimeException e) {
            return true;
        }
    }

    /** True when the Quest Generator is installed and enabled. */
    public static boolean questGeneratorLoaded() {
        com.hypixel.hytale.server.core.plugin.PluginBase p = com.hypixel.hytale.server.core.plugin.PluginManager.get()
            .getPlugin(com.hypixel.hytale.common.plugin.PluginIdentifier.fromString("Hledjolf:QuestGenerator"));
        return p != null && p.isEnabled();
    }

    private void help(Mapper m, Caller c) {
        c.tell("cmd.help.title");
        if (c.op || (c.creative && m.settings.creativeFind)) c.tell("cmd.help.find");
        if (c.op || (c.creative && m.settings.creativeMarkers)) c.tell("cmd.help.mark");
        if (c.op || (c.creative && m.settings.creativeChanges)) c.tell("cmd.help.changes");
        if (c.op || (c.creative && m.settings.creativeDescribe)) c.tell("cmd.help.describe");
        if (c.op) {
            c.tell("cmd.help.route");
            c.tell("cmd.help.network");
            c.tell("cmd.help.scan");
            c.tell("cmd.help.census");
            c.tell("cmd.help.landmarks");
            c.tell("cmd.help.generator");
            c.tell("cmd.help.hunt");
            c.tell("cmd.help.map");
        }
    }

    private String submit(Mapper m, Caller c, String name, WorkRunner.Priority p, Stepper job, Runnable whenDone) {
        return submit(m, c, name, p, job, whenDone, () -> {});
    }

    private String submit(Mapper m, Caller c, String name, WorkRunner.Priority p, Stepper job, Runnable whenDone, Runnable whenFailed) {
        c.later();
        String refused = m.submit(name, p, c.world.getName(), c.id.toString(), job, st -> {
            try {
                if (st == Stepper.Status.FAILED) {
                    c.tell("cmd.jobFailed", "name", name);
                } else if (st == Stepper.Status.DONE) {
                    whenDone.run();
                }
                if (st != Stepper.Status.DONE) whenFailed.run();
            } finally {
                c.answeredOne();
            }
        });
        if (refused != null) {
            c.say(refused);
            c.answeredOne();
        }
        return refused;
    }

    private Clock clock(World w) {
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

    // ---------------------------------------------------------------------------------------------------
    // find
    // ---------------------------------------------------------------------------------------------------

    private void find(Mapper m, Caller c, List<String> words) {
        Args a = Args.options(words, 1);
        if (a.problem != null || a.rest.isEmpty()) {
            if (a.problem != null) c.say(a.problem); else c.tell("cmd.find.usage");
            return;
        }
        FinderKind kind = FinderKind.byId(a.rest.get(0).toLowerCase(Locale.ROOT));
        if (kind == null) {
            c.tell("cmd.find.kind");
            return;
        }
        String what = a.rest.size() > 1 ? Args.join(a.rest, 1) : "any";
        int radius = Math.min(a.radius == null ? 4 : a.radius, m.settings.maxRadiusChunks);
        FinderQuery q = new FinderQuery(kind, what, c.pos).radius(radius);
        if (a.up != null || a.down != null) q.bands(a.up == null ? 0 : a.up, a.down == null ? 0 : a.down);
        if (a.all) {
            if (!c.op && !m.settings.creativeBuriedOres && kind == FinderKind.ORE) {
                c.tell("cmd.find.buriedForOps");
            } else {
                q.all();
            }
        }
        if (c.op) q.asOperator();
        WorldState ws;
        synchronized (m.lock) {
            ws = m.world(c.world.getName());
        }
        if (ws == null) return;
        if (kind == FinderKind.MOB) {
            List<FinderRow> rows;
            synchronized (m.lock) {
                rows = MobFinder.find(q, ws.entities, radius * ws.chunks.sectionSize(), ws.chunks.sectionSize(), m.lang);
            }
            show(m, c, kind, rows, a.mark);
            return;
        }
        if (kind == FinderKind.PREFAB) {
            findPrefabs(m, c, what, radius * ws.chunks.sectionSize());
            return;
        }
        FinderJob job;
        synchronized (m.lock) {
            job = new FinderJob(q, FinderJob.finderFor(q, ws.chunks, m.lang), ws.chunks, ws.inventory, clock(c.world), null);
        }
        long started = System.currentTimeMillis();
        int size = ws.chunks.sectionSize();
        int ccx = Math.floorDiv(c.pos.x, size), ccz = Math.floorDiv(c.pos.z, size);
        // Stop waiting for unloaded chunks after a while: a command answers with what's loaded.
        Stepper bounded = new Stepper() {
            private boolean fresh;

            @Override
            public Status step(Slice slice) {
                if (!fresh) {
                    // HM-005 P6: another plugin's block writes fire no events; the change counter catches them.
                    ws.revalidate(ccx - radius, ccz - radius, ccx + radius, ccz + radius);
                    if (kind == FinderKind.SPAWNER) ws.refreshSpawners(ccx - radius, ccz - radius, ccx + radius, ccz + radius);
                    fresh = true;
                }
                Status s = job.step(slice);
                if (s == Status.CONTINUE && System.currentTimeMillis() - started > FINDER_WAIT_MS) return Status.DONE;
                return s;
            }

            @Override
            public String failure() {
                return job.failure();
            }

            /** The scan's summaries computed on a worker (V1.1 §2.9.3), passed through. */
            @Override
            public java.util.function.Supplier<Object> computation() {
                return job.computation();
            }
        };
        c.tell("cmd.find.looking", "kind", kind.id(), "what", what, "radius", radius);
        submit(m, c, "find " + kind.id(), WorkRunner.Priority.INTERACTIVE, bounded, () -> {
            List<FinderRow> rows;
            int notLoaded;
            synchronized (m.lock) {
                rows = new ArrayList<>(job.rows());
                notLoaded = job.scan().notLoaded().size();
            }
            show(m, c, kind, rows, a.mark);
            if (notLoaded > 0) c.tell("cmd.find.notLoaded", "n", notLoaded);
        });
    }

    private void show(Mapper m, Caller c, FinderKind kind, List<FinderRow> rows, boolean mark) {
        if (rows.isEmpty()) {
            c.tell("cmd.nothing");
            return;
        }
        int n = Math.min(rows.size(), MAX_LINES);
        for (int i = 0; i < n; i++) {
            FinderRow r = rows.get(i);
            String count = r.count > 1 ? c.lang.get(r.atLeast ? "cmd.row.atLeast" : "cmd.row.count", "n", r.count) : "";
            c.tell("cmd.row", "n", i + 1, "label", r.label, "count", count, "where", r.where);
        }
        if (rows.size() > n) c.tell("cmd.more", "n", rows.size() - n);
        if (!mark) return;
        int marked = 0;
        synchronized (m.lock) {
            for (int i = 0; i < n; i++) {
                FinderRow r = rows.get(i);
                if (addMarker(m, c, r.label, icon(kind), r.pos, "finder") != null) marked++;
            }
        }
        c.tell("cmd.marked", "n", marked);
    }

    static String icon(FinderKind k) {
        String i = k.id();
        return MarkerBook.ICONS.contains(i) ? i : "poi";
    }

    private void findPrefabs(Mapper m, Caller c, String what, int radiusBlocks) {
        if ("any".equals(what)) {
            c.tell("cmd.find.prefabName");
            return;
        }
        Map<String, Object> query = new LinkedHashMap<>();
        List<Object> kinds = new ArrayList<>();
        kinds.add(what);
        query.put("kinds", kinds);
        query.put("radius", (long) Math.min(radiusBlocks, 512));
        query.put("limit", 10L);
        poll(m, c, "find prefab", places -> places.findPrefabs(WorldPos.of(c.world.getName(), c.pos).toJson(), query), result -> {
            List<?> rows = (List<?>) result;
            int i = 0;
            for (Object o : rows) {
                Map<?, ?> r = (Map<?, ?>) o;
                Map<?, ?> p = (Map<?, ?>) r.get("pos");
                c.tell("cmd.prefabRow", "n", ++i, "prefab", r.get("prefab"), "family", r.get("family"), "pieces", r.get("pieces"),
                    "match", r.get("match"), "x", p.get("x"), "y", p.get("y"), "z", p.get("z"));
            }
        });
    }

    /** Runs one places call as Hal's Mapper itself, then shows its answer. */
    private void poll(Mapper m, Caller c, String name, java.util.function.Function<ModPlaces, String> call, java.util.function.Consumer<Object> ok) {
        ModPlaces places;
        String handle;
        List<Stepper> jobs;
        synchronized (m.lock) {
            places = m.places.bind(SELF);
            handle = call.apply(places);
            jobs = m.places.drainJobs();
        }
        Runnable report = () -> {
            Answer a;
            synchronized (m.lock) {
                a = places.poll(handle);
            }
            if (Answer.OK.equals(a.status)) {
                ok.accept(a.result);
            } else if (Answer.NONE.equals(a.status)) {
                c.tell("cmd.nothing");
            } else if (Answer.NOT_AVAILABLE.equals(a.status)) {
                c.tell("cmd.notAvailable");
            } else if (!Answer.PENDING.equals(a.status)) {
                c.tell("cmd.didntWork", "reason", a.reason, "field", a.field != null ? " (" + a.field + ")" : "");
            }
        };
        if (jobs.isEmpty()) {
            report.run();
            return;
        }
        for (Stepper s : jobs) submit(m, c, name, WorkRunner.Priority.INTERACTIVE, s, report);
    }

    // ---------------------------------------------------------------------------------------------------
    // mark
    // ---------------------------------------------------------------------------------------------------

    private static String owner(Caller c) {
        return "player:" + c.id;
    }

    /**
     * A player marker's name (2026-11-19): "SunlitPrairie665's Camp", the owner's name and the label. Unique, since a
     * player's labels are (mark add refuses a second "Camp"). Other markers (from mods) go by their id.
     */
    private static String markerName(Marker k, Caller c) {
        if (k.owner == null || !k.owner.startsWith("player:")) return k.id;
        String who = null;
        if (k.owner.equals(owner(c)) && c.ref != null) {
            who = c.ref.getUsername();
        } else {
            try {
                PlayerRef p = Universe.get().getPlayer(UUID.fromString(k.owner.substring("player:".length())));
                if (p != null) who = p.getUsername();
            } catch (IllegalArgumentException ignored) {
                // not a player's id: fall through to the marker id
            }
        }
        return who == null ? k.id : who + "'s " + k.label;
    }

    /**
     * The marker a command names: its id, "Name's Label" (that player's marker, which must be visible to the caller),
     * or a bare label (the caller's own). Null when there's none. Under the lock.
     */
    private static Marker findMarker(Mapper m, Caller c, String text) {
        String t = text.trim();
        Marker byId = m.book.get(t);
        if (byId != null) return byId;
        String ownerKey = owner(c), label = t;
        int i = t.toLowerCase(Locale.ROOT).indexOf("'s ");
        if (i > 0) {
            PlayerRef p = Universe.get().getPlayerByUsername(t.substring(0, i), NameMatching.EXACT_IGNORE_CASE);
            if (p != null) {
                ownerKey = "player:" + p.getUuid();
                label = t.substring(i + 3).trim();
            }
        }
        for (Marker k : m.book.listByOwner(ownerKey)) {
            if (!k.label.equalsIgnoreCase(label)) continue;
            boolean visible = k.owner.equals(owner(c)) || c.op || k.all || k.players.contains(c.id.toString());
            return visible ? k : null;
        }
        return null;
    }

    /** Adds a marker only the caller sees. Under the lock. Null when refused (and says why). */
    private String addMarker(Mapper m, Caller c, String label, String icon, Pos at, String source) {
        MarkerBook.Spec s = new MarkerBook.Spec();
        s.owner = owner(c);
        s.pos = WorldPos.of(c.world.getName(), at);
        s.label = label.length() > 48 ? label.substring(0, 48) : label;
        s.icon = icon;
        s.players.add(c.id.toString());
        s.source = source;
        MarkerBook.Outcome o = m.book.add(s);
        if (!o.ok) {
            c.tell("cmd.mark.refused", "reason", o.reason);
            return null;
        }
        return o.id;
    }

    private void mark(Mapper m, Caller c, List<String> words) {
        String what = words.size() > 1 ? words.get(1).toLowerCase(Locale.ROOT) : "";
        synchronized (m.lock) {
            switch (what) {
                case "add": {
                    if (words.size() < 3) {
                        c.tell("cmd.mark.addUsage");
                        return;
                    }
                    String label = Args.join(words, 2);
                    for (Marker k : m.book.listByOwner(owner(c))) {
                        if (k.label.equalsIgnoreCase(label)) {
                            c.tell("cmd.mark.duplicate", "label", k.label);
                            return;
                        }
                    }
                    String id = addMarker(m, c, label, "poi", c.pos, "manual");
                    Marker added = id == null ? null : m.book.get(id);
                    if (added != null) c.tell("cmd.mark.added", "name", markerName(added, c));
                    return;
                }
                case "list": {
                    List<Marker> mine = m.book.listByOwner(owner(c));
                    if (mine.isEmpty()) c.tell("cmd.mark.none");
                    for (Marker k : mine) c.tell("cmd.mark.row", "name", markerName(k, c), "x", k.pos.x, "y", k.pos.y, "z", k.pos.z, "world", k.pos.world);
                    return;
                }
                case "remove": {
                    if (words.size() < 3) {
                        c.tell("cmd.mark.removeUsage");
                        return;
                    }
                    if (words.get(2).equalsIgnoreCase("all-mine")) {
                        c.tell("cmd.mark.removedCount", "n", m.book.removeByOwner(owner(c)));
                        return;
                    }
                    Marker k = findMarker(m, c, Args.join(words, 2));
                    if (k == null || (!k.owner.equals(owner(c)) && !c.op)) {
                        c.tell("cmd.mark.notYours");
                        return;
                    }
                    String gone = markerName(k, c);
                    m.book.remove(k.id);
                    c.tell("cmd.mark.removed", "id", gone);
                    return;
                }
                case "share": {
                    share(m, c, words);
                    return;
                }
                default:
                    c.tell("cmd.mark.usage");
            }
        }
    }

    /** Shares a marker by re-adding it with the new viewer added. Under the lock. */
    private void share(Mapper m, Caller c, List<String> words) {
        if (words.size() < 4) {
            c.tell("cmd.mark.shareUsage");
            return;
        }
        // The marker's name may be several words: the last word is who it's shared with.
        Marker k = findMarker(m, c, String.join(" ", words.subList(2, words.size() - 1)));
        if (k == null || (!k.owner.equals(owner(c)) && !c.op)) {
            c.tell("cmd.mark.notYours");
            return;
        }
        String to = words.get(words.size() - 1);
        MarkerBook.Spec s = new MarkerBook.Spec();
        s.owner = k.owner;
        s.modId = k.modId;
        s.pos = k.pos;
        s.label = k.label;
        s.icon = k.icon;
        s.vague = k.vague;
        s.radius = k.radius;
        s.players.addAll(k.players);
        s.ops = k.ops;
        s.all = k.all;
        s.expires = k.expires;
        s.source = k.source;
        if (to.equalsIgnoreCase("all")) {
            if (!c.op) {
                c.tell("cmd.mark.allForOps");
                return;
            }
            s.all = true;
        } else if (to.equalsIgnoreCase("ops")) {
            s.ops = true;
        } else {
            PlayerRef p = Universe.get().getPlayerByUsername(to, NameMatching.EXACT_IGNORE_CASE);
            if (p == null) {
                c.tell("cmd.mark.noPlayer", "name", to);
                return;
            }
            s.players.add(p.getUuid().toString());
        }
        m.book.remove(k.id);
        MarkerBook.Outcome o = m.book.add(s);
        Marker shared = o.ok ? m.book.get(o.id) : null;
        if (o.ok) c.tell("cmd.mark.shared", "id", shared == null ? o.id : markerName(shared, c)); else c.tell("cmd.mark.shareFailed", "reason", o.reason);
    }

    // ---------------------------------------------------------------------------------------------------
    // changes, describe
    // ---------------------------------------------------------------------------------------------------

    private void changes(Mapper m, Caller c, List<String> words) {
        Integer r = words.size() > 1 ? Args.number(words.get(1)) : null;
        int radius = r == null ? m.settings.dncRadius : Math.max(0, Math.min(r, c.op ? DncSettings.MAX_RADIUS : m.settings.dncRadius));
        WorldState ws;
        DncJob job;
        synchronized (m.lock) {
            ws = m.world(c.world.getName());
            if (ws == null) return;
            DncSettings st = new DncSettings();
            st.ignore.clear();
            st.ignore.addAll(m.dncIgnore());
            job = new DncJob(c.id.toString(), c.pos, radius, ws.chunks, ws.generator, BaselineFallback.NONE, st, m.lang);
            if (!dncJobs.start(job)) {
                c.tell("cmd.changes.running");
                return;
            }
        }
        c.tell("cmd.changes.comparing", "radius", radius);
        String refused = submit(m, c, "changes", WorkRunner.Priority.NORMAL, job, () -> {
            ChangeReport rep;
            synchronized (m.lock) {
                rep = job.report();
                dncJobs.finished(c.id.toString());
            }
            for (String n : rep.notices) c.say(n);
            int n = Math.min(rep.lines.size(), MAX_LINES);
            for (int i = 0; i < n; i++) c.say(rep.lines.get(i).text);
            if (rep.lines.size() > n) c.tell("cmd.more", "n", rep.lines.size() - n);
        });
        if (refused != null) {
            synchronized (m.lock) {
                dncJobs.finished(c.id.toString());
            }
        }
    }

    private void describe(Mapper m, Caller c) {
        // A first look at a spot can take a few seconds: past one, say so (V1.1 §4.3.9 item 7).
        java.util.concurrent.atomic.AtomicBoolean said = new java.util.concurrent.atomic.AtomicBoolean();
        halsmapper.hytale.world.GameWork.scheduler().schedule(() -> c.world.execute(() -> {
            if (!said.get()) c.tell("cmd.describe.looking");
        }), 1, java.util.concurrent.TimeUnit.SECONDS);
        poll(m, c, "describe", places -> places.describeSite(WorldPos.of(c.world.getName(), c.pos).toJson(), "detailed", c.id.toString()), result -> {
            said.set(true);
            Map<?, ?> r = (Map<?, ?>) result;
            Map<?, ?> t = (Map<?, ?>) r.get("text");
            c.say(String.valueOf(t.get("text")));
        });
    }

    // ---------------------------------------------------------------------------------------------------
    // route, network, scan (operators)
    // ---------------------------------------------------------------------------------------------------

    /** What a player's last {@code /hm route to} came to. {@code legs}: null while it's worked out, empty when there's no way. */
    record LastRoute(String world, List<WalkRoute.Leg> legs) {}

    /** Each player's own last route: one player's never answers another's {@code /hm route show}. */
    final Map<UUID, LastRoute> routes = new java.util.concurrent.ConcurrentHashMap<>();

    /** Analyzes the chunks covering two points (plus a margin) and returns the network job and its analysis. */
    private VoidAnalysis analysis(Mapper m, WorldState ws, Pos a, Pos b, int marginChunks) {
        int size = ws.chunks.sectionSize();
        VoidAnalysis va = new VoidAnalysis(new WorldView(ws.chunks), ws.name, NetworkParams.parse(Resources.text("halsmapper/network.json")));
        va.add(Math.floorDiv(Math.min(a.x, b.x), size) - marginChunks, Math.floorDiv(Math.min(a.z, b.z), size) - marginChunks,
            Math.floorDiv(Math.max(a.x, b.x), size) + marginChunks, Math.floorDiv(Math.max(a.z, b.z), size) + marginChunks,
            ws.chunks.minSection(), ws.chunks.maxSection());
        return va;
    }

    private void route(Mapper m, Caller c, List<String> words) {
        String what = words.size() > 1 ? words.get(1).toLowerCase(Locale.ROOT) : "";
        if (what.equals("show")) {
            showRoute(m, c);
            return;
        }
        if (!what.equals("to") || words.size() < 3) {
            c.tell("cmd.route.usage");
            return;
        }
        Pos to;
        if (words.size() >= 5 && Args.number(words.get(2)) != null && Args.number(words.get(3)) != null && Args.number(words.get(4)) != null) {
            to = new Pos(Args.number(words.get(2)), Args.number(words.get(3)), Args.number(words.get(4)));
        } else {
            Marker k;
            String named = Args.join(words, 2);
            synchronized (m.lock) {
                k = findMarker(m, c, named);
            }
            if (k == null || !k.pos.world.equals(c.world.getName())) {
                c.tell("cmd.route.noMarker", "id", named);
                return;
            }
            to = k.pos.pos();
        }
        Pos from = c.pos;
        WalkRoute job;
        synchronized (m.lock) {
            WorldState ws = m.world(c.world.getName());
            if (ws == null) return;
            job = new WalkRoute(ws.chunks, ws.name, ws.surface(), m.surveys, NetworkParams.parse(Resources.text("halsmapper/network.json")), from, to);
        }
        c.tell("cmd.route.working");
        LastRoute working = new LastRoute(c.world.getName(), null);
        routes.put(c.id, working);
        long began = System.currentTimeMillis();
        String refused = submit(m, c, "route", WorkRunner.Priority.INTERACTIVE, job, () -> {
            // A newer request of theirs keeps its place.
            routes.replace(c.id, working, new LastRoute(working.world(), List.copyOf(job.legs())));
            m.places.log.accept("route in " + working.world() + " from " + from + " to " + to + ": "
                + (job.legs().isEmpty() ? "no way" : job.legs().size() + " stretches, " + job.length() + " blocks") + ", after "
                + (System.currentTimeMillis() - began) + " ms");
            if (job.legs().isEmpty()) c.tell("cmd.route.none");
            else {
                c.say(routeWords(c.lang, job));
                m.routed.had(c.id.toString(), working.world(), false);
            }
        }, () -> routes.remove(c.id, working));
        if (refused != null) routes.remove(c.id, working);
    }

    /** What {@code /hm route to} answers: how far, and which parts are through caves and over the ground. */
    public static String routeWords(Lang lang, WalkRoute w) {
        List<WalkRoute.Leg> legs = w.legs();
        int caves = 0, ground = 0;
        for (WalkRoute.Leg l : legs) {
            if (l.overland()) ground += l.route.length;
            else caves += l.route.length;
        }
        WalkRoute.Leg first = legs.get(0), last = legs.get(legs.size() - 1);
        String key;
        if (legs.size() == 1) key = first.overland() ? "cmd.route.overland" : "cmd.route.caves";
        else if (legs.size() == 3) key = "cmd.route.between";
        else key = first.overland() ? "cmd.route.in" : "cmd.route.out";
        // The cave mouth the player makes for first: where the first leg ends.
        Pos mouth = first.route.polyline.get(first.route.polyline.size() - 1);
        return lang.get(key, "length", w.length(), "caves", caves, "ground", ground, "x", mouth.x, "y", mouth.y, "z", mouth.z,
            "climb", w.climb(), "drop", w.drop(), "provisional", w.provisional() ? lang.get("cmd.route.provisional") : "")
            + (w.gap() > 0 ? " " + lang.get("cmd.route.gap", "gap", w.gap()) : "") + " " + lang.get("cmd.route.show");
    }

    private void showRoute(Mapper m, Caller c) {
        synchronized (m.lock) {
            LastRoute r = routes.get(c.id);
            if (r == null) {
                c.tell("cmd.route.noRoute");
                return;
            }
            if (r.legs() == null || r.legs().isEmpty()) {
                c.tell(r.legs() == null ? "cmd.route.stillWorking" : "cmd.route.none");
                return;
            }
            if (!c.world.getName().equals(r.world())) {
                c.tell("cmd.route.otherWorld", "world", r.world());
                return;
            }
            // The marks of a route shown before make way for this one's.
            m.book.removeByOwner(owner(c) + ":route");
            List<Pos> marks = halsmapper.core.places.RouteMarks.along(r.legs());
            int n = 0;
            long expires = System.currentTimeMillis() + 10 * 60 * 1000L;
            for (Pos at : marks) {
                MarkerBook.Spec s = new MarkerBook.Spec();
                s.owner = owner(c) + ":route";
                s.pos = WorldPos.of(c.world.getName(), at);
                s.label = c.lang.get("cmd.route.marker", "n", n + 1);
                s.icon = "route";
                s.players.add(c.id.toString());
                s.expires = expires;
                s.source = "route";
                MarkerBook.Outcome o = m.book.add(s);
                if (!o.ok) {
                    c.tell("cmd.route.markedSome", "n", n, "all", marks.size(), "reason", o.reason);
                    return;
                }
                n++;
            }
            c.tell("cmd.route.marked", "n", n);
            m.routed.had(c.id.toString(), r.world(), true);
        }
    }

    private void network(Mapper m, Caller c, List<String> words) {
        if (!c.op || words.size() < 2 || !words.get(1).equalsIgnoreCase("export")) {
            c.tell("cmd.network.usage");
            return;
        }
        Integer r = words.size() > 2 ? Args.number(words.get(2)) : null;
        int radius = r == null ? 2 : Math.max(0, Math.min(r, m.settings.maxRadiusChunks));
        WorldState ws;
        VoidAnalysis va;
        synchronized (m.lock) {
            ws = m.world(c.world.getName());
            if (ws == null) return;
            va = analysis(m, ws, c.pos, c.pos, radius);
        }
        c.tell("cmd.network.working", "radius", radius);
        submit(m, c, "network export", WorkRunner.Priority.NORMAL, va.job(), () -> {
            String text;
            Network net;
            synchronized (m.lock) {
                net = va.network();
                text = GnaExport.write(net, ws.name, ws.chunks.sectionSize());
            }
            String name = "network-" + System.currentTimeMillis() + ".json";
            m.files.writeText(ws.name, name, text);
            int chambers = 0;
            for (Node n : net.nodes()) {
                if (n.type == halsmapper.core.network.NodeType.CHAMBER) chambers++;
            }
            c.tell("cmd.network.wrote", "name", name, "nodes", net.nodeCount(), "chambers", chambers, "edges", net.edgeCount(),
                "kb", text.getBytes(StandardCharsets.UTF_8).length / 1024);
        });
    }

    /** {@code /hm landmarks [radius]}: the landmarks at levels 2 and 3 near you, with their names (operators). */
    private void landmarks(Mapper m, Caller c, List<String> words) {
        if (!c.op) {
            c.tell("cmd.landmarks.opsOnly");
            return;
        }
        Integer r = words.size() > 1 ? Args.number(words.get(1)) : null;
        int radius = r == null ? 256 : Math.max(16, Math.min(r, 2048));
        synchronized (m.lock) {
            halsmapper.core.landmarks.LandmarkBook book = m.landmarks.book(c.world.getName());
            List<halsmapper.core.landmarks.Landmark> near = book.near(c.pos, radius, 2);
            c.tell("cmd.landmarks.title", "n", near.size(), "radius", radius, "total", book.all().size());
            for (halsmapper.core.landmarks.Landmark l : near.subList(0, Math.min(20, near.size()))) {
                int dx = l.pos.x - c.pos.x, dz = l.pos.z - c.pos.z;
                c.tell("cmd.landmarks.row", "name", halsmapper.core.landmarks.LandmarkBook.words(l.name(), c.lang), "level", l.level,
                    "distance", (int) Math.round(Math.sqrt((double) dx * dx + (double) dz * dz)),
                    "dir", c.lang.get("dir." + halsmapper.core.geom.Compass.POINTS[halsmapper.core.geom.Compass.point(halsmapper.core.geom.Compass.heading(dx, dz))]),
                    "x", l.pos.x, "y", l.pos.y, "z", l.pos.z, "seen", book.hasSeen(c.id.toString(), l.id) ? c.lang.get("cmd.landmarks.seen") : "");
            }
        }
    }

    /** {@code /hm generator status} and {@code /hm generator here [radius]} (V1.1 section 2.9.11 h, operators). */
    private void generator(Mapper m, Caller c, List<String> words) {
        if (!c.op) {
            c.tell("cmd.generator.opsOnly");
            return;
        }
        String what = words.size() > 1 ? words.get(1).toLowerCase(Locale.ROOT) : "";
        if (what.equals("status")) {
            for (String line : m.generator.status()) c.say(line);
            return;
        }
        if (!what.equals("here")) {
            c.tell("cmd.generator.usage");
            return;
        }
        Integer r = words.size() > 2 ? Args.number(words.get(2)) : null;
        int radius = r == null ? 32 : Math.max(0, Math.min(r, halsmapper.hytale.Generator.FURTHEST));
        String world = c.world.getName();
        String why = m.generator.cannot(world);
        if (why != null) {
            c.tell("cmd.generator.cannot", "why", why);
            return;
        }
        c.tell("cmd.generator.asking", "radius", radius);
        c.later();
        m.generator.near(world, c.pos, radius).whenComplete((found, err) -> c.world.execute(() -> {
          try {
            if (found == null) {
                c.tell("cmd.generator.cannot", "why", m.generator.cannot(world) == null ? "the generator failed" : m.generator.cannot(world));
                return;
            }
            List<halsmapper.core.placements.Placement> shown = new java.util.ArrayList<>();
            int scenery = 0;
            for (halsmapper.core.placements.Placement p : found) {
                if (halsmapper.core.placements.Placement.scenery(p.prefab)) scenery++;
                else shown.add(p);
            }
            c.tell("cmd.generator.title", "n", shown.size(), "radius", radius, "scenery", scenery);
            for (halsmapper.core.placements.Placement p : shown.subList(0, Math.min(16, shown.size()))) {
                Double integrity = m.generator.integrity(world, p);
                c.tell("cmd.generator.row", "indent", "  ".repeat(Math.min(4, p.depth())), "prefab", p.prefab, "x", p.origin.x, "y", p.origin.y, "z", p.origin.z,
                    "yaw", p.yaw,
                    "fitted", p.fitted ? c.lang.get("cmd.generator.fitted", "shifts", p.columnShifts == null ? 0 : p.columnShifts.size()) : "",
                    "underground", Boolean.TRUE.equals(p.underground) ? c.lang.get("cmd.generator.underground") : "",
                    "integrity", integrity == null ? "" : c.lang.get("cmd.generator.integrity", "percent", Math.round(integrity * 100)));
            }
          } finally {
            c.answeredOne();
          }
        }));
    }

    /** {@code /hm census <radius> [new]} and {@code /hm census stop} (V1.1 section 2.9.8). */
    private void census(Mapper m, Caller c, List<String> words) {
        if (!c.op) {
            c.tell("cmd.census.opsOnly");
            return;
        }
        String what = words.size() > 1 ? words.get(1).toLowerCase(Locale.ROOT) : "";
        if (what.equals("stop")) {
            c.tell(m.census.stop() ? "cmd.census.stopping" : "cmd.census.none");
            return;
        }
        Integer r = Args.number(what);
        boolean makeNew = words.size() > 2 && words.get(2).equalsIgnoreCase("new");
        if (r == null || r < 1 || r > halsmapper.hytale.Census.MAX_RADIUS || (words.size() > 2 && !makeNew)) {
            c.tell("cmd.census.usage", "max", halsmapper.hytale.Census.MAX_RADIUS);
            return;
        }
        String no = m.census.start(c.world, Math.floorDiv(c.pos.x, 32), Math.floorDiv(c.pos.z, 32), r, makeNew, new halsmapper.hytale.Census.Listener() {
            @Override
            public void progress(int percent, int done, int total, long seconds) {
                c.tell("cmd.census.progress", "percent", percent, "done", done, "total", total, "minutes", seconds / 60);
            }

            @Override
            public void finished(java.nio.file.Path folder, int done, int absent, long seconds, boolean failed) {
                c.tell(failed ? "cmd.census.failed" : "cmd.census.done", "done", done, "absent", absent, "minutes", seconds / 60, "folder", folder);
            }
        });
        if (no == null) c.tell(makeNew ? "cmd.census.startedNew" : "cmd.census.started", "chunks", 4 * r * r);
        else c.say(c.lang.get(no));
    }

    private void scan(Mapper m, Caller c, List<String> words) {
        String what = words.size() > 1 ? words.get(1).toLowerCase(Locale.ROOT) : "status";
        if (!c.op) {
            c.tell("cmd.scan.opsOnly");
            return;
        }
        WorldState ws;
        synchronized (m.lock) {
            ws = m.world(c.world.getName());
        }
        if (ws == null) return;
        if (what.equals("rescan")) {
            ScanJob job;
            synchronized (m.lock) {
                int size = ws.chunks.sectionSize();
                int cx = Math.floorDiv(c.pos.x, size), cz = Math.floorDiv(c.pos.z, size);
                for (int sy = ws.chunks.minSection(); sy <= ws.chunks.maxSection(); sy++) ws.inventory.markSectionDirty(cx, sy, cz);
                ScanRequest req = new ScanRequest(c.pos).radius(0);
                req.waitForUnloaded = false;
                job = new ScanJob(req, ws.chunks, ws.inventory, clock(c.world), (s, band) -> {});
            }
            submit(m, c, "rescan", WorkRunner.Priority.INTERACTIVE, job, () -> c.tell("cmd.scan.rescanned"));
            return;
        }
        synchronized (m.lock) {
            if (m.runner() == null) c.tell("cmd.scan.noRunner"); else c.say(m.runner().describe());
            c.tell("cmd.scan.world", "chunks", ws.inventory.recordCount(), "kb", ws.inventory.estimatedBytes() / 1024);
            if (m.signatures() == null) c.tell("cmd.scan.signaturesBuilding");
            else c.tell("cmd.scan.signatures", "n", m.signatures().size(), "prefabs", m.signatures().prefabCount());
            c.tell("cmd.scan.markers", "n", m.book.size());
        }
    }
}
