package halsmapper.hytale.bridge;

import halsmapper.core.placements.Placement;
import hledjolf.proscenium.api.Anchor;
import hledjolf.proscenium.api.Answer;
import hledjolf.proscenium.api.Found;
import hledjolf.proscenium.api.Pending;
import hledjolf.proscenium.api.Pos;
import hledjolf.proscenium.api.PrefabOptions;
import hledjolf.proscenium.api.Proscenium;
import hledjolf.proscenium.api.Register;
import hledjolf.proscenium.api.SheetInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Hal's Mapper locates, Proscenium registers. From our own reading of the generator
 * (V1.1 §2.9.11): the game's buildings a sheet names, by {@code register} with source {@code game}; camps found by their
 * spawn markers, by {@code registerPrefab} at the outermost placement (§2.9.10); what no sheet names, by
 * {@code reportSeen}; and coverage. With Proscenium's {@code prefabInterest} (PRO-D053, HM-D095 3), every other outermost
 * placement it calls a {@code place} or a {@code landmark} is pointed at too, and what it calls {@code none} isn't counted.
 * A placement under the ground carries the {@code underground} tag (PRO-023). Every reference to Proscenium is in this
 * class, touched only once it's loaded.
 */
public final class ProsceniumBridge {
    public static final String OWNER = "Hledjolf:HalsMapper";
    /** How far around a group's centre a placement may be. */
    static final int NEAR = 24;
    /** At most this many {@code register} calls a poll (§2.9.11 f). */
    static final int PER_POLL = 50;
    /** At most this many {@code prefabInterest} questions open at once. */
    static final int INTEREST_AT_ONCE = 16;
    static final String PLACE = "place", LANDMARK = "landmark", NONE = "none";
    static final List<String> UNDERGROUND = List.of("underground");

    /** A group of creatures' spawn markers, and what's alive there by marker type. */
    public record Group(String world, int x, int y, int z, Map<String, Integer> inhabitants) {}

    /** Our reader, as the bridge sees it. */
    public interface Reader {
        CompletableFuture<List<Placement>> near(String world, halsmapper.core.geom.Pos at, int radius);

        Boolean covered(String world, int x, int z);

        /** Measured now, on the world's thread; null when not all its ground is in memory. */
        Double integrity(String world, Placement p);

        java.util.Collection<Placement> kept(String world);

        Map<String, Integer> unnamed(String world, Set<String> named);

        /** Counts up each time the world's store changes; -1 when it can't say (then the counts are taken each time). */
        default int changes(String world) {
            return -1;
        }

        List<String> worlds();

        /** The game's environment at the middle of its box, on the world's thread; null when that chunk isn't loaded. */
        String environment(String world, Placement p);

        /** What's alive in each one's own box, by spawn marker type, side by side; on the world's thread. */
        List<Map<String, Integer>> inhabitants(String world, List<Placement> ps);

        /** Members of its group, itself included; one or none when it's alone. */
        List<Placement> group(String world, Placement p);

        /** Top pieces whose group changed since last asked: to be registered again. */
        List<Placement> regrouped(String world);
    }

    private final Consumer<String> log;
    private final Reader reader;
    private final List<Asking> asking = new ArrayList<>();
    private final List<Asking> pending = new ArrayList<>();
    /** The game's buildings waiting to be registered, parents first. */
    private final Map<String, ArrayDeque<Placement>> toRegister = new HashMap<>();
    /** Bare prefab to the sheet that names it (the highest priority). */
    private volatile Map<String, String> sheets = Map.of();
    private final Map<String, Map<String, Integer>> seenSent = new HashMap<>();
    /** Per world, what the last counts were taken from: the store's changes, the sheets and the answers about interest. */
    private final Map<String, List<Object>> seenFrom = new HashMap<>();
    /** Outermost placements no sheet names, waiting for their prefab's interest and then to be pointed at. */
    private final Map<String, ArrayDeque<Placement>> toPoint = new HashMap<>();
    /** Proscenium's answer for each prefab asked: place, landmark or none. */
    private final Map<String, String> interest = new HashMap<>();
    private final Map<String, Pending<Answer>> interestAsked = new HashMap<>();
    /** False once Proscenium turns out to have no {@code prefabInterest} (before 1.0.0+dev.47): then nothing is pointed at. */
    private volatile boolean interestApi = true;
    private final List<Object[]> pointing = new ArrayList<>();
    private int registered;
    private int refused;
    private int pointed;
    private int pointRefused;
    /** Every non-scenery placement under each outermost (by its key), for the buildings inside a compound. */
    private final Map<String, List<Placement>> under = new HashMap<>();
    /** Buildings inside a registered compound, waiting to be pointed at, parents first (§2.9.11 f; PRO-D064). */
    private final Map<String, ArrayDeque<Placement>> toCompound = new HashMap<>();
    /** What each outermost was last registered with, so registering it again (a new group) keeps them. */
    private final Map<String, Map<String, Integer>> inhabitantsSent = new HashMap<>();
    private int inside;
    /** Buildings inside a compound that Proscenium refused: what's under them takes the next ancestor up. */
    private final Set<String> refusedInside = new java.util.HashSet<>();
    /** False once this Proscenium turns out to take no {@code group} or {@code environment} (a Proscenium from before it took groups). */
    private volatile boolean extrasApi = true;

    private ProsceniumBridge(Consumer<String> log, Reader reader) {
        this.log = log;
        this.reader = reader;
    }

    /** Null when Proscenium isn't there or hasn't started. Registers as its coverage source. */
    public static ProsceniumBridge open(Consumer<String> log, Reader reader) {
        Proscenium p;
        try {
            p = Proscenium.lookup();
        } catch (LinkageError e) {
            return null;
        }
        if (p == null) return null;
        ProsceniumBridge b = new ProsceniumBridge(log, reader);
        p.registerCoverage(OWNER, (world, at) -> reader.covered(world, at.x(), at.z()));
        b.readSheets(p);
        return b;
    }

    private static final class Asking {
        final Group g;
        CompletableFuture<List<Placement>> near;
        Pending<Answer> registering;
        Placement placement;
        /** The self-test's: register the first few top placements found, as if markers stood in each. */
        int fanOut;

        Asking(Group g) {
            this.g = g;
        }
    }

    // ------------------------------------------------------------------ set pieces other mods put up

    /** A place another mod registered, as a landmark and a marker need it. */
    public record SetPiece(String locale, String sheet, String name, halsmapper.core.geom.Pos anchor, halsmapper.core.geom.Pos min,
                           halsmapper.core.geom.Pos max) {}

    /** The places in a world registered from one of these sheets; null while Proscenium can't say. Any thread. */
    public static List<SetPiece> setPieces(String world, List<String> sheets) {
        Proscenium p = Proscenium.lookup();
        if (p == null) return null;
        StringBuilder q = new StringBuilder("{\"sheet\": [");
        for (String s : sheets) q.append(q.charAt(q.length() - 1) == '[' ? "" : ", ").append('"').append(s).append('"');
        Found<hledjolf.proscenium.api.LocaleInfo> f = p.locales(q.append("]}").toString(), null);
        if (f == null || !f.ok()) return null;
        List<SetPiece> out = new ArrayList<>();
        for (hledjolf.proscenium.api.LocaleInfo l : f.places()) {
            if (l.orphaned() || l.bounds() == null || !world.equals(l.anchor().world())) continue;
            out.add(new SetPiece(l.id(), l.sheet(), p.name(l.id(), "title"), pos(l.anchor().at()), pos(l.bounds().min()), pos(l.bounds().max())));
        }
        return out;
    }

    // ------------------------------------------------------------------ sheets and the game's buildings

    /** True when the sheets now name other prefabs than before. */
    private boolean readSheets(Proscenium p) {
        Found<SheetInfo> f = p.matchers(null);
        if (f == null || !f.ok()) return false;
        Map<String, String> now = new TreeMap<>();
        Map<String, Integer> best = new HashMap<>();
        for (SheetInfo s : f.places()) for (String pf : s.prefabs()) {
            if (!pf.startsWith("hytale:")) continue;
            String bare = pf.substring(7);
            Integer was = best.get(bare);
            if (was == null || s.priority() > was) {
                best.put(bare, s.priority());
                now.put(bare, s.id());
            }
        }
        if (now.equals(sheets)) return false;
        sheets = now;
        return true;
    }

    public int sheetCount() {
        return sheets.size();
    }

    /** A chunk's placements as kept (any thread): those a sheet names wait to be registered. */
    public void answered(String world, List<Placement> kept) {
        Map<String, String> s = sheets;
        synchronized (this) {
            ArrayDeque<Placement> q = toRegister.computeIfAbsent(world, k -> new ArrayDeque<>());
            ArrayDeque<Placement> point = toPoint.computeIfAbsent(world, k -> new ArrayDeque<>());
            for (Placement p : kept) {
                if (Placement.scenery(p.prefab)) continue;
                if (p.parent != null) {
                    Placement top = p.outermost();
                    List<Placement> l = under.computeIfAbsent(top.key(), k -> new ArrayList<>());
                    if (!l.contains(p)) {
                        l.add(p);
                        // Its compound is already registered: point at it too.
                        if (top.locale != null && !top.locale.isEmpty()) compound(world, List.of(p));
                    }
                }
                if (p.locale != null) continue;
                if (s.containsKey(p.prefab)) q.add(p);
                // Two of the game's prefabs can share an origin (a crypt entrance and its path's spawner): the one under a
                // Parts folder goes last, so the building takes the anchor (PRO-032).
                else if (p.parent == null && interestApi && !NONE.equals(interest.get(p.prefab))) {
                    if (p.prefab.contains("Parts")) point.addLast(p);
                    else point.addFirst(p);
                }
            }
        }
    }

    /** The nearest ancestor a sheet also names, or null. */
    private Placement namedAncestor(Placement p) {
        for (Placement up = p.parent; up != null; up = up.parent) if (sheets.containsKey(up.prefab)) return up;
        return null;
    }

    private void registerSome(Proscenium p, String world) {
        ArrayDeque<Placement> q = toRegister.get(world);
        if (q == null) return;
        for (int i = 0, n = q.size(); i < PER_POLL && i < n; i++) {
            Placement pl = q.poll();
            if (pl == null) return;
            String sheet = sheets.get(pl.prefab);
            if (sheet == null || pl.locale != null) continue;
            Placement up = namedAncestor(pl);
            if (up != null && up.locale == null) {
                // Parents first: put it back behind its parent, which is still on its way.
                q.add(pl);
                continue;
            }
            Double integrity = reader.integrity(world, pl);
            Anchor at = new Anchor(world, pos(pl.origin), pl.yaw, false);
            String parent = up == null ? null : up.locale;
            Answer a = null;
            if (extrasApi) try {
                a = p.register(OWNER, sheet, at, new Register(null, "game", integrity, parent, null, pl.columnShifts, tags(pl), group(world, pl),
                    reader.environment(world, pl)));
            } catch (LinkageError e) {
                noExtras();
            }
            if (!extrasApi) a = p.register(OWNER, sheet, at, new Register(null, "game", integrity, parent, null, pl.columnShifts, tags(pl)));
            if (a != null && a.ok()) {
                pl.locale = a.id();
                registered++;
                if (pl.parent == null) registeredTop(world, pl);
            } else if (a != null && !"forgotten".equals(a.code())) {
                refused++;
                if (refused <= 20) log.accept("proscenium: " + pl.prefab + " at " + pl.origin + " refused: " + a.code() + " " + a.message());
            }
        }
    }

    private void noExtras() {
        if (!extrasApi) return;
        extrasApi = false;
        log.accept("proscenium: this Proscenium takes no group or environment (it predates them); registering without them");
    }

    /** {@code group:<world>:<first member>} for a top piece in a group of two or more; else null (a group of one sends nothing). */
    private String group(String world, Placement p) {
        if (p.group == null) return null;
        return reader.group(world, p).size() < 2 ? null : "group:" + world + ":" + p.group;
    }

    /** {@code underground} when its top is below the generator's ground; null leaves what was sent before. */
    private static List<String> tags(Placement p) {
        return Boolean.TRUE.equals(p.underground) ? UNDERGROUND : null;
    }

    // ------------------------------------------------------------------ what Proscenium finds worth a place

    /** Proscenium's answer for a prefab, asking once when it isn't known yet; null while waiting or when it can't say. */
    private String interest(Proscenium p, String prefab) {
        String known = interest.get(prefab);
        if (known != null || !interestApi) return known;
        Pending<Answer> q = interestAsked.get(prefab);
        if (q == null) {
            if (interestAsked.size() >= INTEREST_AT_ONCE) return null;
            try {
                interestAsked.put(prefab, p.prefabInterest("hytale:" + prefab));
            } catch (LinkageError e) {
                interestApi = false;
                synchronized (this) {
                    toPoint.clear();
                }
                log.accept("proscenium: this Proscenium has no prefabInterest (before 1.0.0+dev.47); only sheets and camps are registered");
            }
            return null;
        }
        if (!q.done()) return null;
        interestAsked.remove(prefab);
        Answer a = q.get();
        String said = a != null && a.ok() && (PLACE.equals(a.id()) || LANDMARK.equals(a.id())) ? a.id() : NONE;
        interest.put(prefab, said);
        return said;
    }

    /** Points at some of a world's outermost placements Proscenium finds worth it. */
    private void pointSome(Proscenium p, String world) {
        ArrayDeque<Placement> q = toPoint.get(world);
        if (q == null || !interestApi) return;
        int sent = 0;
        for (int i = 0, n = q.size(); i < n && sent < PER_POLL; i++) {
            Placement pl = q.poll();
            if (pl == null) return;
            if (pl.locale != null) continue;
            String said = interest(p, pl.prefab);
            if (!interestApi) return;
            if (said == null) {
                q.add(pl);
                continue;
            }
            if (NONE.equals(said)) continue;
            pointing.add(new Object[] {pl, registerPrefab(p, world, pl, inhabitantsSent.getOrDefault(pl.key(), Map.of()), null), world});
            pl.locale = "";
            sent++;
        }
    }

    // ------------------------------------------------------------------ the buildings inside a compound (§2.9.11 f; PRO-D064)

    /**
     * Queues these buildings under a registered compound, shallowest first so parents go first. However the compound
     * was registered, by a sheet or pointed at: a sheet that names a compound may describe its marks, but registers no
     * places for the buildings in it. A building a sheet names itself goes by its sheet instead.
     */
    private synchronized void compound(String world, List<Placement> ps) {
        ArrayDeque<Placement> q = toCompound.computeIfAbsent(world, k -> new ArrayDeque<>());
        List<Placement> sorted = new ArrayList<>(ps);
        sorted.sort((a, b) -> Integer.compare(a.depth(), b.depth()));
        Map<String, String> s = sheets;
        for (Placement p : sorted) {
            if (p.locale == null && !Placement.scenery(p.prefab) && !s.containsKey(p.prefab) && !q.contains(p)) q.add(p);
        }
    }

    /** An outermost now has a locale: the buildings under it wait their turn. */
    private void registeredTop(String world, Placement top) {
        List<Placement> l = under.get(top.key());
        if (l != null) compound(world, l);
    }

    /**
     * Points at some buildings inside registered compounds that {@code prefabInterest} calls a {@code place}: each with its
     * nearest registered ancestor as {@code parent} and the markers in its own box as {@code inhabitants}.
     */
    private void compoundSome(Proscenium p, String world, int budget) {
        ArrayDeque<Placement> q = toCompound.get(world);
        if (q == null || !interestApi || budget <= 0) return;
        List<Placement> ready = new ArrayList<>();
        List<String> parents = new ArrayList<>();
        for (int i = 0, n = q.size(); i < n && ready.size() < budget; i++) {
            Placement pl = q.poll();
            if (pl == null) break;
            if (pl.locale != null) continue;
            String said = interest(p, pl.prefab);
            if (!interestApi) return;
            if (said == null) {
                q.add(pl);
                continue;
            }
            if (!PLACE.equals(said)) continue;
            String parent = registeredAncestor(p, pl);
            if (parent == null) {
                q.add(pl);
                continue;
            }
            if (parent.isEmpty()) continue;
            ready.add(pl);
            parents.add(parent);
        }
        if (ready.isEmpty()) return;
        List<Map<String, Integer>> lives = reader.inhabitants(world, ready);
        for (int i = 0; i < ready.size(); i++) {
            Placement pl = ready.get(i);
            pointing.add(new Object[] {pl, registerPrefab(p, world, pl, lives.get(i), parents.get(i)), null});
            pl.locale = "";
        }
    }

    /**
     * The locale of the nearest ancestor that's registered; null while one that will be is still on its way (parents first);
     * empty when the compound itself was refused or forgotten.
     */
    private String registeredAncestor(Proscenium p, Placement pl) {
        for (Placement up = pl.parent; up != null; up = up.parent) {
            String loc = up.locale;
            if (loc != null && !loc.isEmpty()) return loc;
            if ("".equals(loc)) return null;
            if (up.parent == null) return "";
            if (Placement.scenery(up.prefab) || refusedInside.contains(up.key())) continue;
            String said = interest(p, up.prefab);
            if (said == null || PLACE.equals(said)) return null;
        }
        return "";
    }

    /** Top pieces whose group changed are registered again with the new id (registering again replaces it). */
    private void regroup(String world) {
        for (Placement pl : reader.regrouped(world)) {
            String loc = pl.locale;
            if (loc == null || loc.isEmpty()) continue;
            pl.locale = null;
            synchronized (this) {
                if (sheets.containsKey(pl.prefab)) toRegister.computeIfAbsent(world, k -> new ArrayDeque<>()).addFirst(pl);
                else toPoint.computeIfAbsent(world, k -> new ArrayDeque<>()).addFirst(pl);
            }
        }
    }

    private void pointed() {
        for (Iterator<Object[]> it = pointing.iterator(); it.hasNext(); ) {
            Object[] o = it.next();
            Placement pl = (Placement) o[0];
            @SuppressWarnings("unchecked")
            Pending<Answer> r = (Pending<Answer>) o[1];
            if (!r.done()) continue;
            it.remove();
            Answer a = r.get();
            if (a != null && a.ok()) {
                pl.locale = a.id();
                if (o[2] != null) {
                    pointed++;
                    registeredTop((String) o[2], pl);
                } else {
                    inside++;
                }
            } else {
                pl.locale = null;
                if (o[2] == null) refusedInside.add(pl.key());
                pointRefused++;
                if (pointRefused <= 20) log.accept("proscenium: " + pl.prefab + " at " + pl.origin + " refused: " + (a == null ? "no answer" : a.code() + " " + a.message()));
            }
        }
    }

    /** What no sheet names, by prefab, for Proscenium's operator window: when it changed. */
    private void reportSeen(Proscenium p) {
        for (String w : reader.worlds()) {
            // Counting walks the world's whole store, and this runs every round in every world: count again only when
            // the store, the sheets or what Proscenium has said about interest changed, and no answer is still due.
            int changes = reader.changes(w);
            List<Object> from = List.of(changes, System.identityHashCode(sheets), interest.size());
            if (changes >= 0 && interestAsked.isEmpty() && from.equals(seenFrom.get(w))) continue;
            Map<String, Integer> counts = new TreeMap<>();
            reader.unnamed(w, sheets.keySet()).forEach((k, v) -> {
                // With prefabInterest, only what Proscenium finds worth something counts, once it has said.
                if (interestApi && !PLACE.equals(interest(p, k)) && !LANDMARK.equals(interest.get(k))) return;
                counts.put("hytale:" + k, v);
            });
            if (counts.equals(seenSent.get(w))) {
                seenFrom.put(w, from);
                continue;
            }
            Answer a = p.reportSeen(OWNER, w, counts);
            if (a == null || a.ok()) {
                seenSent.put(w, counts);
                seenFrom.put(w, from);
            }
        }
    }

    public synchronized String summary() {
        int waiting = 0;
        for (ArrayDeque<Placement> q : toRegister.values()) waiting += q.size();
        int toGo = 0;
        for (ArrayDeque<Placement> q : toPoint.values()) toGo += q.size();
        return registered + " of the game's buildings registered, " + waiting + " waiting, " + refused + " refused; " + sheets.size() + " prefabs named by sheets; "
            + (interestApi ? pointed + " places and landmarks pointed at, " + toGo + " waiting, " + pointRefused + " refused, " + interest.size() + " prefabs judged; "
                + inside + " buildings inside them, " + compoundWaiting() + " waiting"
                : "no prefabInterest in this Proscenium");
    }

    private int compoundWaiting() {
        int n = 0;
        for (ArrayDeque<Placement> q : toCompound.values()) n += q.size();
        return n;
    }

    // ------------------------------------------------------------------ camps by their markers

    /** Starts asking about a group. Any thread; the answers come in {@link #poll}. */
    public synchronized void ask(Group g) {
        Asking a = new Asking(g);
        a.near = reader.near(g.world(), new halsmapper.core.geom.Pos(g.x(), g.y(), g.z()), NEAR);
        asking.add(a);
    }

    /** For the self-test: the placements within {@code radius}, then the first {@code max} top ones as camps. */
    public synchronized void askAround(String world, int x, int y, int z, int radius, int max) {
        Asking a = new Asking(new Group(world, x, y, z, Map.of()));
        a.fanOut = max;
        a.near = reader.near(world, new halsmapper.core.geom.Pos(x, y, z), radius);
        asking.add(a);
    }

    public synchronized int pending() {
        int waiting = 0;
        for (ArrayDeque<Placement> q : toRegister.values()) waiting += q.size();
        return asking.size() + pending.size() + waiting + pointing.size() + compoundWaiting();
    }

    /** Moves each question on that has an answer, and registers some of this world's buildings. On its thread. */
    public synchronized void poll(String world) {
        asking.addAll(pending);
        pending.clear();
        Proscenium p = Proscenium.lookup();
        if (p == null) {
            asking.clear();
            return;
        }
        if (readSheets(p)) {
            for (String w : reader.worlds()) answered(w, new ArrayList<>(reader.kept(w)));
            log.accept("proscenium: the sheets name " + sheets.size() + " prefabs; registering again from what's kept");
        }
        regroup(world);
        registerSome(p, world);
        pointSome(p, world);
        compoundSome(p, world, PER_POLL);
        pointed();
        reportSeen(p);
        for (Iterator<Asking> it = asking.iterator(); it.hasNext(); ) {
            Asking a = it.next();
            // Only this world's: registering reads its blocks (integrity), and this runs on this world's thread. Another
            // world's question waits for that world's round (CD-271: "Assert not in thread" from the portal instances).
            if (!world.equals(a.g.world())) continue;
            if (a.registering == null) {
                if (!a.near.isDone()) continue;
                List<Placement> found = a.near.getNow(null);
                if (found == null) {
                    log.accept("camp at " + at(a.g) + ": the generator can't be asked here");
                    it.remove();
                    continue;
                }
                if (a.fanOut > 0) {
                    it.remove();
                    log.accept("self-test: " + found.size() + " placements around " + at(a.g));
                    List<Asking> more = new ArrayList<>();
                    List<Placement> tops = new ArrayList<>();
                    for (Placement pl : found) {
                        Placement top = pl.outermost();
                        if (more.size() == a.fanOut || Placement.scenery(top.prefab) || tops.contains(top)) continue;
                        tops.add(top);
                        Asking b = new Asking(new Group(a.g.world(), top.origin.x, top.origin.y, top.origin.z, Map.of()));
                        b.placement = top;
                        b.registering = registerPrefab(p, a.g.world(), top, Map.of(), null);
                        more.add(b);
                    }
                    pending.addAll(more);
                    continue;
                }
                Placement in = innermost(found, a.g);
                if (in == null) {
                    // PRO-D037 2: markers in no placement are left for now.
                    log.accept("camp at " + at(a.g) + ": the markers stand in no placement the generator made");
                    it.remove();
                    continue;
                }
                a.placement = in.outermost();
                if (a.placement != in) log.accept("camp at " + at(a.g) + ": in " + in.prefab + ", part of " + a.placement.prefab);
                inhabitantsSent.put(a.placement.key(), a.g.inhabitants());
                a.registering = registerPrefab(p, a.g.world(), a.placement, a.g.inhabitants(), null);
                continue;
            }
            if (!a.registering.done()) continue;
            it.remove();
            Answer r = a.registering.get();
            if (r == null || !r.ok()) {
                log.accept("camp " + a.placement.prefab + " at " + at(a.g) + ": Proscenium refused (" + (r == null ? "no answer" : r.code() + " " + r.message()) + ")");
                continue;
            }
            a.placement.locale = r.id();
            registeredTop(a.g.world(), a.placement);
            Double integrity = a.placement.integrity;
            log.accept("camp " + a.placement.prefab + " at " + a.placement.origin + " is " + r.id() + ", inhabitants " + a.g.inhabitants()
                + (integrity != null ? String.format(", integrity %.0f%%", integrity * 100) : ""));
        }
    }

    private Pending<Answer> registerPrefab(Proscenium p, String world, Placement pl, Map<String, Integer> inhabitants, String parent) {
        Double integrity = reader.integrity(world, pl);
        if (extrasApi) try {
            return p.registerPrefab(OWNER, world, "hytale:" + pl.prefab, pos(pl.origin), pl.yaw,
                new PrefabOptions(inhabitants, parent, pl.columnShifts, integrity, tags(pl), group(world, pl), reader.environment(world, pl)));
        } catch (LinkageError e) {
            noExtras();
        }
        return p.registerPrefab(OWNER, world, "hytale:" + pl.prefab, pos(pl.origin), pl.yaw, new PrefabOptions(inhabitants, parent, pl.columnShifts, integrity, tags(pl)));
    }

    /** The smallest non-scenery placement whose box holds the group's centre (4 blocks of give up and down). */
    private static Placement innermost(List<Placement> places, Group g) {
        Placement best = null;
        for (Placement p : places) {
            if (Placement.scenery(p.prefab) || !p.holds(g.x(), g.y(), g.z(), 4)) continue;
            if (best == null || p.footprint() < best.footprint()) best = p;
        }
        return best;
    }

    private static halsmapper.core.geom.Pos pos(Pos p) {
        return new halsmapper.core.geom.Pos(p.x(), p.y(), p.z());
    }

    private static Pos pos(halsmapper.core.geom.Pos p) {
        return new Pos(p.x, p.y, p.z);
    }

    private static String at(Group g) {
        return g.world() + " " + g.x() + " " + g.y() + " " + g.z();
    }
}
