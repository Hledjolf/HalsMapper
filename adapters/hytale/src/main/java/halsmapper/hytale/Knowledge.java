package halsmapper.hytale;

import halsmapper.core.geom.Pos;
import halsmapper.core.json.Json;
import halsmapper.core.landmarks.Landmark;
import halsmapper.core.landmarks.LandmarkBook;
import halsmapper.core.landmarks.LandmarkJob;
import halsmapper.core.places.NetworkSiteDescriber;
import halsmapper.hytale.bridge.EventsBridge;
import halsmapper.hytale.bridge.KnowItAllBridge;
import halsmapper.hytale.world.HytaleLife;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a player comes to know through Hal's Mapper (Hal's Mapper 1.1, cluster c1): signs of life in descriptions,
 * landmarks and their names, the two events and their conditions, and KnowItAll's remembered landmarks. Wired once at start.
 */
final class Knowledge {
    /** A description names the landmark the viewer is in, or one this near. */
    static final int NAMED_NEAR = 16;

    private final Mapper m;
    private boolean knowItAll;
    /** When each player last had each thing, in memory only: for the conditions' {@code within}. */
    private final Map<String, Long> lately = new java.util.concurrent.ConcurrentHashMap<>();

    Knowledge(Mapper m) {
        this.m = m;
    }

    void install(NetworkSiteDescriber describer, java.util.function.Consumer<String> info) {
        HytaleLife life = new HytaleLife();
        knowItAll = loaded("Hledjolf:KnowItAll");
        if (knowItAll) {
            try {
                knowItAll = KnowItAllBridge.present();
            } catch (LinkageError e) {
                m.warn("KnowItAll is installed but its api doesn't match (" + e + "): landmarks aren't remembered");
                knowItAll = false;
            }
        }
        if (knowItAll) life.knowItAll = KnowItAllBridge::knowsCreature;
        describer.life = life;
        describer.places = this::landmarkAt;
        describer.described = this::described;
        m.routed = (player, world, shown) -> {
            synchronized (m.lock) {
                note(m.landmarks.book(world), player, shown ? "routed:shown" : "routed");
            }
        };
        boolean events = EventsBridge.install(this::had, m::warn);
        m.landmarks.listeners.add(new Landmarks.Listener() {
            @Override
            public void issued(String world, Landmark l) {
                if (knowItAll && l.locale == null) KnowItAllBridge.changed(l.id, facts(l));
            }

            @Override
            public void renamed(String world, Landmark l, Landmark.Name old) {
                // A Proscenium place's names are Proscenium's: KnowItAll takes described names only from a subject's owner.
                if (knowItAll && l.locale == null) KnowItAllBridge.changed(l.id, facts(l));
            }

            @Override
            public void round(String world) {
                link(world);
                setPieces(world);
            }

            @Override
            public void seen(String world, String player, Landmark l) {
                LandmarkBook book = m.landmarks.book(world);
                note(book, player, "seen");
                note(book, player, "seen:" + l.id);
                note(book, player, "seen:level:" + l.level);
                if (l.level >= 3) note(book, player, "seen:level:2");
                if (knowItAll) {
                    Map<String, Object> pos = new LinkedHashMap<>();
                    pos.put("world", world);
                    pos.put("x", (long) l.pos.x);
                    pos.put("y", (long) l.pos.y);
                    pos.put("z", (long) l.pos.z);
                    if (l.locale != null) {
                        String no = KnowItAllBridge.seenPlace(player, KnowItAllBridge.placeSubject(l.locale), pos);
                        if (no != null) m.warn("KnowItAll didn't note " + l.id + " seen, on " + KnowItAllBridge.placeSubject(l.locale) + ": " + no);
                    }
                    else KnowItAllBridge.seen(player, l.id, pos, l.name() == null ? null : l.name().id);
                }
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("player", player);
                e.put("landmark", l.id);
                e.put("level", (long) l.level);
                e.put("world", world);
                e.put("name", l.name() == null ? "" : LandmarkBook.words(l.name(), m.lang));
                EventsBridge.emit(EventsBridge.SEEN, Json.write(e), world);
            }
        });
        if (knowItAll) {
            KnowItAllBridge.register(this::ids, id -> {
                synchronized (m.lock) {
                    Landmark l = find(id);
                    return l == null || l.destroyed ? null : facts(l);
                }
            }, m::warn);
        }
        boolean map = false;
        if (loaded("Hledjolf:CustomAffordances")) {
            try {
                map = halsmapper.hytale.bridge.AffordancesBridge.install(
                    player -> halsmapper.hytale.command.HmCommand.startTreasureMap(m, player, "easy"), m::warn);
            } catch (LinkageError e) {
                m.warn("CustomAffordances is installed but its api doesn't match (" + e + "): no folded map behind the books");
            }
        }
        m.landmarks.camps = Camps.open(m);
        if (m.landmarks.camps != null) info.accept("Proscenium: camps found by their spawn markers are registered as places");
        if (map) info.accept("CustomAffordances: outcome " + halsmapper.hytale.bridge.AffordancesBridge.TREASURE_MAP + " registered");
        info.accept("landmarks: " + (knowItAll ? "remembered by KnowItAll" : "KnowItAll isn't installed: signs of life from the server's Memories")
            + (events ? "; events and conditions registered with CommandDeck" : ""));
    }

    /** Whether a plugin is loaded and enabled, asked of the game: touching another mod's classes first would fail without it. */
    static boolean loaded(String id) {
        try {
            com.hypixel.hytale.server.core.plugin.PluginBase p = com.hypixel.hytale.server.core.plugin.PluginManager.get()
                .getPlugin(com.hypixel.hytale.common.plugin.PluginIdentifier.fromString(id));
            return p != null && p.isEnabled();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private List<String> ids() {
        synchronized (m.lock) {
            List<String> out = new ArrayList<>();
            for (String w : m.worldNames()) for (Landmark l : m.landmarks.book(w).all()) if (!l.destroyed && l.locale == null) out.add(l.id);
            return out;
        }
    }

    /** The level each landmark last gave Proscenium's subject, so it's said once and again when it changes. */
    private final Map<String, Integer> levelSaid = new java.util.HashMap<>();

    /**
     * One entry in Field Notes, not two (V1.1 §2.9.11 e, HM-D103): a landmark whose placement Proscenium has registered
     * keeps the locale; our own subject is retired with {@code supersededBy} the place's, and our level fact goes on the
     * place's subject (it may not be there yet: tried each round until KnowItAll takes it). On the world's thread.
     */
    private void link(String world) {
        List<Landmark> open = new ArrayList<>();
        LandmarkBook book;
        synchronized (m.lock) {
            book = m.landmarks.book(world);
            for (Landmark l : book.all()) if (!l.destroyed && l.prefab != null) open.add(l);
        }
        if (open.isEmpty()) return;
        java.util.Set<String> prefabs = new java.util.HashSet<>();
        for (Landmark l : open) prefabs.add(l.prefab);
        Map<String, List<halsmapper.core.placements.Placement>> placed = new java.util.HashMap<>();
        for (halsmapper.core.placements.Placement p : m.generator.kept(world)) {
            String loc = p.locale;
            if (loc != null && !loc.isEmpty() && prefabs.contains(p.prefab)) placed.computeIfAbsent(p.prefab, k -> new ArrayList<>()).add(p);
        }
        for (Landmark l : open) {
            String loc = null;
            for (halsmapper.core.placements.Placement p : placed.getOrDefault(l.prefab, List.of())) {
                if (LandmarkBook.isPlacement(l, p.prefab, p.origin)) {
                    loc = p.locale;
                    break;
                }
            }
            if (loc != null && !loc.equals(l.locale)) {
                String before = l.locale;
                synchronized (m.lock) {
                    book.located(l, loc);
                }
                levelSaid.remove(l.id);
                if (knowItAll && before == null) KnowItAllBridge.retire(l.id, facts(l), KnowItAllBridge.placeSubject(loc));
            }
            if (!knowItAll || l.locale == null || Integer.valueOf(l.level).equals(levelSaid.get(l.id))) continue;
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("Hledjolf:HalsMapper/level", (long) l.level);
            if (KnowItAllBridge.annotate(KnowItAllBridge.placeSubject(l.locale), f)) levelSaid.put(l.id, l.level);
        }
    }

    /** Sheets whose places are landmarks with a marker for everyone: set pieces other mods put up and take down. */
    static final List<String> SET_PIECES = List.of("Hledjolf:CalendarSeasons/nativity");
    static final String SET_OWNER = "place:" + KnowItAllBridge.OWNER;
    private static final long SET_EVERY_MS = 5_000;
    private final Map<String, Long> setAsked = new java.util.HashMap<>();
    private Boolean proscenium;

    /**
     * The set pieces Proscenium has registered in this world, as landmarks and markers: added once one is registered, gone
     * once it's unregistered. Asked for, not heard from its events, so a restart or a missed event leaves nothing behind.
     * On the world's thread.
     */
    private void setPieces(String world) {
        long now = System.currentTimeMillis();
        List<halsmapper.core.landmarks.Candidate> there = new ArrayList<>();
        Map<String, halsmapper.core.markers.MarkerBook.Spec> marks = new LinkedHashMap<>();
        synchronized (setAsked) {
            Long last = setAsked.get(world);
            if (last != null && now - last < SET_EVERY_MS) return;
            setAsked.put(world, now);
            if (proscenium == null) proscenium = loaded("Hledjolf:Proscenium");
        }
        if (proscenium) {
            List<halsmapper.hytale.bridge.ProsceniumBridge.SetPiece> found;
            try {
                found = halsmapper.hytale.bridge.ProsceniumBridge.setPieces(world, SET_PIECES);
            } catch (LinkageError e) {
                m.warn("Proscenium is installed but its api doesn't match (" + e + "): no markers for the set pieces it registers");
                proscenium = false;
                return;
            }
            if (found == null) return;
            for (halsmapper.hytale.bridge.ProsceniumBridge.SetPiece p : found) {
                there.add(halsmapper.core.landmarks.Candidates.setPiece(world, p.sheet(), p.locale(), p.anchor(), p.min(), p.max()));
                halsmapper.core.markers.MarkerBook.Spec s = new halsmapper.core.markers.MarkerBook.Spec();
                s.owner = SET_OWNER + ":" + p.locale();
                s.pos = halsmapper.core.markers.WorldPos.of(world, p.anchor());
                String name = p.name() == null || p.name().isBlank() ? p.locale() : p.name();
                s.label = name.length() > halsmapper.core.markers.MarkerBook.MAX_LABEL ? name.substring(0, halsmapper.core.markers.MarkerBook.MAX_LABEL) : name;
                s.icon = "poi";
                s.all = true;
                s.source = "place";
                marks.put(s.owner, s);
            }
        }
        m.landmarks.standing(world, there, now);
        synchronized (m.lock) {
            for (halsmapper.core.markers.Marker k : m.book.listByOwner(SET_OWNER)) {
                if (!k.pos.world.equals(world)) continue;
                halsmapper.core.markers.MarkerBook.Spec s = marks.get(k.owner);
                if (s != null && s.pos.equals(k.pos) && s.label.equals(k.label)) marks.remove(k.owner);
                else m.book.remove(k.id);
            }
            for (halsmapper.core.markers.MarkerBook.Spec s : marks.values()) {
                halsmapper.core.markers.MarkerBook.Outcome o = m.book.add(s);
                if (!o.ok) m.warn("no marker for " + s.owner + ": " + o.reason);
            }
        }
    }

    private Landmark find(String id) {
        for (String w : m.worldNames()) {
            Landmark l = m.landmarks.book(w).get(id);
            if (l != null) return l;
        }
        return null;
    }

    /**
     * The provider's facts, with {@code Hledjolf:HalsMapper/underground} when the landmark lies below the generator's
     * ground there (KIA-029: Field Notes lists places as Surface or Underground).
     */
    private Map<String, Object> facts(Landmark l) {
        Map<String, Object> f = LandmarkJob.facts(l, m.lang);
        String world = null;
        synchronized (m.lock) {
            for (String w : m.worldNames()) if (m.landmarks.book(w).get(l.id) == l) world = w;
        }
        Integer ground = world == null ? null : m.generator.groundHeight(world, l.pos.x, l.pos.z);
        if (ground != null) {
            int top = l.bounds.isEmpty() ? l.pos.y : Math.max(l.pos.y, l.bounds.maxY);
            if (top < ground - 2) {
                f = new java.util.LinkedHashMap<>(f);
                f.put("Hledjolf:HalsMapper/underground", true);
            }
        }
        return f;
    }

    private void note(LandmarkBook book, String player, String what) {
        book.had(player, what);
        lately.put(player + "|" + what, System.currentTimeMillis());
    }

    /** Has this player had that, ever or lately? Over every world's book. */
    private boolean had(String player, String what, int withinSeconds) {
        if (withinSeconds > 0) {
            Long t = lately.get(player + "|" + what);
            return t != null && System.currentTimeMillis() - t <= withinSeconds * 1000L;
        }
        synchronized (m.lock) {
            for (String w : m.worldNames()) if (m.landmarks.book(w).has(player, what)) return true;
            return false;
        }
    }

    private String[] landmarkAt(String world, Pos viewer, String player) {
        synchronized (m.lock) {
            for (Landmark l : m.landmarks.book(world).near(viewer, LandmarkBook.SPACING[3], 2)) {
                long dx = l.pos.x - viewer.x, dz = l.pos.z - viewer.z;
                if (!LandmarkBook.inside(l, viewer) && dx * dx + dz * dz > (long) NAMED_NEAR * NAMED_NEAR) continue;
                if (l.name() == null) continue;
                String described = LandmarkBook.words(l.name(), m.lang);
                // The name the player knows first ("Mossbottom"), then the described one when it says something else (§2.9.7a).
                String known = !knowItAll ? null
                    : l.locale != null ? KnowItAllBridge.knownNameOf(player, KnowItAllBridge.placeSubject(l.locale)) : KnowItAllBridge.knownName(player, l.id);
                if (known == null || known.isBlank() || known.equalsIgnoreCase(described)) return new String[] {l.id, described};
                return new String[] {l.id, m.lang.get("site.place.knownAs", "known", known, "described", described)};
            }
            return null;
        }
    }

    private void described(NetworkSiteDescriber.Described d) {
        synchronized (m.lock) {
            LandmarkBook book = m.landmarks.book(d.world);
            note(book, d.player, "described");
            if (d.landmark != null) {
                note(book, d.player, "described:landmark");
                note(book, d.player, "described:landmark:" + d.landmark);
            }
            for (String s : d.signs) {
                note(book, d.player, "described:signs");
                note(book, d.player, "described:signs:" + s);
            }
        }
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("player", d.player);
        e.put("world", d.world);
        Map<String, Object> pos = new LinkedHashMap<>();
        pos.put("x", (long) d.pos.x);
        pos.put("y", (long) d.pos.y);
        pos.put("z", (long) d.pos.z);
        e.put("pos", pos);
        e.put("site", d.site);
        e.put("landmark", d.landmark);
        e.put("signs", new ArrayList<Object>(d.signs));
        EventsBridge.emit(EventsBridge.DESCRIBED, Json.write(e), d.world);
    }
}
