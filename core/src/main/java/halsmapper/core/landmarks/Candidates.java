package halsmapper.core.landmarks;

import halsmapper.core.geom.Pos;
import halsmapper.core.json.Json;
import halsmapper.core.lang.Lang;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.network.NodeType;
import halsmapper.core.prefab.Families;
import halsmapper.core.prefab.PrefabHit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Landmark candidates (V1.1 §2.9.7) from what Hal's Mapper already knows of a place: the survey's network (cave mouths,
 * large and huge caverns), prefabs recognised by their blocks, the generator's one-of-a-kind prefabs, and other mods'
 * {@code halsmapper.landmarks.json} rules ({@link Rules}).
 */
public final class Candidates {
    private Candidates() {}

    /** The kinds that are always level-2 landmarks unless an operator's {@code landmarks.json} says otherwise: treasure rooms. */
    public static final List<String> DEFAULT_ALWAYS = List.of("Monuments/Incidental/Treasure_Rooms/*");

    /** A cavern this wide (peak radius, blocks) is a level-2 candidate; {@link #HUGE} a level-3 one. */
    public static final int LARGE = 6, HUGE = 10;
    /** A prefab known by its blocks counts from this match (lower ones are mostly not there, 2026-12-04). */
    public static final int MATCH = 60;
    /** Families that are places in their own right at level 3: settlements, dungeons, monuments. */
    static final String[] SETTLEMENTS = {"Npc/", "Dungeon/", "Monuments/Unique", "Orbis/Goblins", "Orbis/Trork", "Scarak_Hives"};

    public static List<Candidate> fromNetwork(Network net, String world) {
        List<Candidate> out = new ArrayList<>();
        for (Node n : net.nodes()) {
            if (n.provisional) continue;
            Pos at = n.floor != null ? n.floor : n.pos;
            if (n.type == NodeType.ENTRANCE) {
                Candidate c = new Candidate(id(world, "mouth", at), Candidate.MOUTH, at, 40, 2, "landmark.noun.caveMouth");
                c.underground = false;
                out.add(c);
            } else if ((n.type == NodeType.CHAMBER || n.type == NodeType.RAVINE) && n.radius >= LARGE) {
                boolean huge = n.radius >= HUGE;
                Candidate c = new Candidate(id(world, "cavern", n.pos), Candidate.CAVERN, at, (huge ? 60 : 30) + n.radius * (huge ? 2 : 1),
                    huge ? 3 : 2, huge ? "landmark.noun.hugeCavern" : "landmark.noun.largeCavern");
                c.underground = true;
                if (!n.bounds.isEmpty()) {
                    c.bounds.add(n.bounds.minX, n.bounds.minY, n.bounds.minZ);
                    c.bounds.add(n.bounds.maxX, n.bounds.maxY, n.bounds.maxZ);
                }
                long wet = 0;
                for (int v : n.fluids.values()) wet += v;
                c.flooded = n.floorArea > 0 && wet * 100 >= (long) n.floorArea * LandmarkBook.FLOODED;
                out.add(c);
            }
        }
        return out;
    }

    /** Named prefabs, from {@code lang}'s {@code prefab.*} names; families an operator turned off are left out. */
    public static List<Candidate> fromPrefabs(List<PrefabHit> hits, String world, Lang lang, Families families) {
        return fromPrefabs(hits, world, lang, families, null);
    }

    /** As above; a prefab matching one of {@code always}'s patterns is always a level-2 landmark (§2.9.7, HM-085). */
    public static List<Candidate> fromPrefabs(List<PrefabHit> hits, String world, Lang lang, Families families, List<String> always) {
        List<Candidate> out = new ArrayList<>();
        for (PrefabHit h : hits) {
            if (h.bounds.isEmpty() || (h.tier == 3 && h.match < MATCH) || (families != null && !families.enabled(h.prefab))) continue;
            String key = nounKey(lang, h.prefab);
            if (key == null) continue;
            boolean settlement = false;
            for (String s : SETTLEMENTS) settlement |= h.prefab.startsWith(s);
            Pos at = new Pos((h.bounds.minX + h.bounds.maxX) / 2, h.bounds.minY, (h.bounds.minZ + h.bounds.maxZ) / 2);
            boolean alw = false;
            if (always != null) for (String a : always) alw |= halsmapper.core.describe.GlobMatch.fits(a, h.prefab);
            Candidate c = new Candidate(id(world, "prefab", h.anchor), Candidate.PREFAB, at, 100 + h.match / 2.0, settlement && !alw ? 3 : 2, key);
            c.underground = h.underground;
            c.always = alw;
            c.bounds.add(h.bounds.minX, h.bounds.minY, h.bounds.minZ);
            c.bounds.add(h.bounds.maxX, h.bounds.maxY, h.bounds.maxZ);
            // Only a record of the placement (not its blocks alone) can say it's ruined.
            c.integrity = h.tier == 3 ? 100 : h.match;
            c.prefab = h.prefab;
            out.add(c);
        }
        return out;
    }

    /** The generator's one-of-a-kind prefabs: {@code name} and {@code pos}, as the census has them. */
    public static Candidate unique(String world, String name, Pos at) {
        return new Candidate(id(world, "unique", at), Candidate.UNIQUE, at, 300, 3, "landmark.noun.unique." + name);
    }

    /** {@code prefab.<path>}, the longest folder first, one folder of a key standing for any ({@code Cave/Nodes/*}). */
    public static String nounKey(Lang lang, String prefab) {
        String p = prefab;
        while (true) {
            if (lang.has("prefab." + p)) return "prefab." + p;
            int slash = p.lastIndexOf('/');
            if (slash < 0) return null;
            for (int a = p.indexOf('/'); a >= 0 && a < slash; a = p.indexOf('/', a + 1)) {
                String any = "prefab." + p.substring(0, a + 1) + "*" + p.substring(p.indexOf('/', a + 1));
                if (lang.has(any)) return any;
            }
            p = p.substring(0, slash);
        }
    }

    /** {@code <world>.<what>.<x>,<y>,<z>}. Never a slash: another mod reads the mod's id as everything before the last one. */
    static String id(String world, String what, Pos p) {
        return noSlash(world.replace('/', '_').replace(' ', '_') + "/" + what + "/" + p.x + "," + p.y + "," + p.z);
    }

    /** An id as it was up to 1.1.1, {@code <world>/<what>/<x>,<y>,<z>}, as it is now. */
    static String noSlash(String id) {
        return id == null ? null : id.replace('/', '.');
    }

    /**
     * A set piece another mod put up and registered with Proscenium: its sheet's last part gives the noun
     * ({@code landmark.noun.place.nativity}). Always a landmark, and KnowItAll knows it by the place's own subject.
     */
    public static Candidate setPiece(String world, String sheet, String locale, Pos anchor, Pos min, Pos max) {
        String what = sheet.substring(sheet.lastIndexOf('/') + 1);
        Candidate c = new Candidate(id(world, "set-" + what, anchor), Candidate.SET, anchor, 1000, 2, "landmark.noun.place." + what);
        c.bounds.add(min.x, min.y, min.z);
        c.bounds.add(max.x, max.y, max.z);
        c.always = true;
        c.locale = locale;
        return c;
    }

    /**
     * Other mods' named places ({@code halsmapper.landmarks.json}, §2.9.7): {@code prefab} rules (a prefab name pattern,
     * {@code *} for any text), {@code place} rules by a cluster of a prefab family, and {@code region} rules by bounds. A rule
     * that isn't right is left out with a problem; the others stay. Environment, fluid, block and road rules wait for the
     * graph layer (1.2).
     */
    public static final class Rules {
        private static final class Rule {
            String kind, name, match, family;
            int level = 2, minCount, within;
            int[] bounds;
        }

        private final List<Rule> rules = new ArrayList<>();
        public final List<String> problems = new ArrayList<>();
        /** Prefab patterns that are always level-2 landmarks ({@code landmarks.json}'s {@code always}; §2.9.7, HM-085). */
        public volatile List<String> always = DEFAULT_ALWAYS;

        /** Reads {@code landmarks.json}'s {@code always}; true when it was there and right. */
        public boolean always(String jsonText, String from) {
            try {
                List<Object> l = Json.arr(Json.parseObject(jsonText).get("always"));
                if (l == null) {
                    problems.add(from + ": no always list");
                    return false;
                }
                List<String> out = new ArrayList<>();
                for (Object x : l) if (x instanceof String && !((String) x).isBlank()) out.add(((String) x).trim());
                always = List.copyOf(out);
                return true;
            } catch (RuntimeException e) {
                problems.add(from + ": " + e.getMessage());
                return false;
            }
        }

        public Rules load(String jsonText, String from) {
            List<Object> list;
            try {
                list = Json.arr(Json.parseObject(jsonText).get("landmarks"));
            } catch (RuntimeException e) {
                problems.add(from + ": " + e.getMessage());
                return this;
            }
            if (list == null) {
                problems.add(from + ": no landmarks list");
                return this;
            }
            for (Object o : list) {
                Map<String, Object> m = Json.obj(o);
                Rule r = new Rule();
                r.kind = m == null ? null : Json.str(m, "kind", null);
                r.name = m == null ? null : Json.str(m, "name", null);
                r.level = m == null ? 2 : (int) Math.max(2, Math.min(3, Json.num(m, "level", 2)));
                Map<String, Object> where = m == null ? null : Json.obj(m.get("where"));
                if (r.kind == null || r.name == null) {
                    problems.add(from + ": a landmark needs a kind and a name");
                    continue;
                }
                switch (r.kind) {
                    case "prefab":
                        r.match = Json.str(m, "match", null);
                        if (r.match == null) problems.add(from + ": " + r.name + " has no match");
                        else rules.add(r);
                        break;
                    case "place":
                        r.family = where == null ? null : Json.str(where, "prefabFamily", null);
                        r.minCount = where == null ? 0 : (int) Json.num(where, "minCount", 0);
                        r.within = where == null ? 0 : (int) Json.num(where, "within", 0);
                        if (r.family == null || r.minCount < 1 || r.within < 1 || r.within > 256) {
                            problems.add(from + ": " + r.name + " needs where.prefabFamily, minCount and within (up to 256); others wait for 1.2");
                        } else {
                            rules.add(r);
                        }
                        break;
                    case "region": {
                        List<Object> b = where == null ? null : Json.arr(where.get("bounds"));
                        if (b == null || b.size() != 2) {
                            problems.add(from + ": " + r.name + " needs where.bounds; regions by environment or fluid wait for 1.2");
                            break;
                        }
                        List<Object> a = Json.arr(b.get(0)), z = Json.arr(b.get(1));
                        r.bounds = new int[] {((Number) a.get(0)).intValue(), ((Number) a.get(1)).intValue(), ((Number) z.get(0)).intValue(),
                            ((Number) z.get(1)).intValue()};
                        rules.add(r);
                        break;
                    }
                    default:
                        problems.add(from + ": " + r.name + ": kind " + r.kind + " waits for 1.2");
                }
            }
            return this;
        }

        /** Sidecar candidates among these prefab hits, and every region rule that reaches the area. */
        public List<Candidate> candidates(List<PrefabHit> hits, String world, int x0, int z0, int x1, int z1) {
            List<Candidate> out = new ArrayList<>();
            for (Rule r : rules) {
                switch (r.kind) {
                    case "prefab":
                        for (PrefabHit h : hits) {
                            if (!halsmapper.core.describe.GlobMatch.fits(r.match, h.prefab)) continue;
                            Pos at = new Pos((h.bounds.minX + h.bounds.maxX) / 2, h.bounds.minY, (h.bounds.minZ + h.bounds.maxZ) / 2);
                            Candidate c = new Candidate(id(world, "named", h.anchor), Candidate.SIDECAR, at, 1000, r.level, r.name);
                            c.bounds.add(h.bounds.minX, h.bounds.minY, h.bounds.minZ);
                            c.bounds.add(h.bounds.maxX, h.bounds.maxY, h.bounds.maxZ);
                            c.prefab = h.prefab;
                            out.add(c);
                        }
                        break;
                    case "place": {
                        List<PrefabHit> fam = new ArrayList<>();
                        for (PrefabHit h : hits) if (Families.underPrefix(h.prefab, trim(r.family))) fam.add(h);
                        for (PrefabHit h : fam) {
                            int n = 0, sx = 0, sz = 0, ylow = Integer.MAX_VALUE;
                            for (PrefabHit o : fam) {
                                long dx = o.anchor.x - h.anchor.x, dz = o.anchor.z - h.anchor.z;
                                if (dx * dx + dz * dz > (long) r.within * r.within) continue;
                                n++;
                                sx += o.anchor.x;
                                sz += o.anchor.z;
                                ylow = Math.min(ylow, o.anchor.y);
                            }
                            if (n < r.minCount) continue;
                            // The cluster's place is the hit with the smallest anchor that sees the cluster, so it's the same each time.
                            Pos at = new Pos(sx / n, ylow, sz / n);
                            Candidate c = new Candidate(id(world, "place-" + r.name, h.anchor), Candidate.SIDECAR, at, 1000 + n, r.level, r.name);
                            out.add(c);
                            break;
                        }
                        break;
                    }
                    default: {
                        int[] b = r.bounds;
                        if (Math.max(b[0], b[2]) < x0 || Math.min(b[0], b[2]) > x1 || Math.max(b[1], b[3]) < z0 || Math.min(b[1], b[3]) > z1) break;
                        Pos at = new Pos((b[0] + b[2]) / 2, 0, (b[1] + b[3]) / 2);
                        Candidate c = new Candidate(id(world, "region-" + r.name, at), Candidate.SIDECAR, at, 1000, r.level, r.name);
                        c.bounds.add(Math.min(b[0], b[2]), -1000, Math.min(b[1], b[3]));
                        c.bounds.add(Math.max(b[0], b[2]), 10000, Math.max(b[1], b[3]));
                        out.add(c);
                    }
                }
            }
            return out;
        }

        private static String trim(String s) {
            return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
        }
    }
}
