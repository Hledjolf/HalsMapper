package halsmapper.core.hunt;

import halsmapper.core.json.Json;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Hunt tunables (design V1.2 §2.1, §2.2, §2.6): the per-mode distance rules from {@code hunt.json}, and Medium's
 * marks from {@code huntmarks.json}.
 */
public final class HuntSettings {
    /**
     * One row of V1.2 §2.1's table. Distances are straight-line from the start in blocks; paces are the route's
     * length, overland plus underground. {@code depthMin}/{@code depthMax} -1 = any depth.
     */
    public static final class ModeRule {
        public int minDistance;
        public int maxDistance;
        public int maxPaces;
        public int checkpointsMin;
        public int checkpointsMax;
        /** Edges from the nearest entrance the site must be, at least. */
        public int minEdges;
        public int depthMin = -1;
        public int depthMax = -1;
        /** Easy: when no cave fits, the treasure may be at a cave mouth on the surface. */
        public boolean caveOptional;
        /** A checkpoint must beat the last one's distance from the start by this much (§2.1: 16, Easy 12). */
        public int recordStep = 16;
        /** What the chest holds in this mode (V1.2 §2.2, the template's item list); empty = {@link HuntSettings#contents}. */
        public final List<Item> contents = new ArrayList<>();
        /**
         * Easy (2026-11-15): no two checkpoints more than this many paces apart along the route; nodes are added between
         * (a playtester got lost on a 68-block stretch with three forks and no checkpoint). 0 = no limit.
         */
        public int maxGap;

        public ModeRule() {}

        ModeRule(int minD, int maxD, int paces, int cpMin, int cpMax, int edges, int depthMin, int depthMax, boolean caveOptional, int recordStep) {
            this.minDistance = minD;
            this.maxDistance = maxD;
            this.maxPaces = paces;
            this.checkpointsMin = cpMin;
            this.checkpointsMax = cpMax;
            this.minEdges = edges;
            this.depthMin = depthMin;
            this.depthMax = depthMax;
            this.caveOptional = caveOptional;
            this.recordStep = recordStep;
        }

        public ModeRule copy() {
            ModeRule c = new ModeRule(minDistance, maxDistance, maxPaces, checkpointsMin, checkpointsMax, minEdges, depthMin, depthMax,
                caveOptional, recordStep);
            c.contents.addAll(contents);
            c.maxGap = maxGap;
            return c;
        }
    }

    /** One stack in the chest: an item id and how many. */
    public static final class Item {
        public final String id;
        public final int count;

        public Item(String id, int count) {
            this.id = id;
            this.count = count;
        }

        @Override
        public String toString() {
            return count + " " + id;
        }
    }

    /**
     * The farthest the hunt's area reaches from its start, in blocks: the survey's area cap (V1.1 §2.9, HM-012) or
     * the operator's radius. A mode whose distances exceed it is clamped to it ({@link HuntCreateJob}).
     */
    public int radius = 96;
    /** A checkpoint is reached within this many blocks of its node. */
    public int reachWithin = 4;
    /** Easy's glow: shown while the hunter is this close to the next node, refreshed this often. */
    public int glowRange = 48;
    public long glowEveryMs = 2000;
    /** Easy's glow particle system (V1.2 §2.6; the playtest picks between the P10 candidates). */
    public String glow = "Lore_Note_Glow";
    /** The container block placed as the chest. */
    public String container = "Furniture_Crude_Chest_Small";
    /** Operator switch: when off, every mode's note is whole from the start. Mode decides otherwise (§2.6). */
    public boolean progressiveNote = true;
    /** Steps per page of the written note. */
    public int stepsPerPage = 4;
    /** Medium's mark candidates, first one that doesn't occur naturally within {@link #markClear} blocks wins. */
    public final List<String> marks = new ArrayList<>();
    public int markClear = 16;
    /**
     * Hard's quiet marks (V1.2 §2.6): a single block that fits the place but not the spot. The first that doesn't
     * occur within {@link #quietClear} blocks replaces the floor block over the chest.
     */
    public final List<String> quiet = new ArrayList<>();
    public int quietClear = 8;
    /**
     * The chest's contents when the mode names none (V1.2 §2.2: without Generous Operator, the template's item list).
     * Playtest 2026-11-12: the chest was placed empty.
     */
    public final List<Item> contents = new ArrayList<>();
    private final Map<HuntMode, ModeRule> rules = new EnumMap<>(HuntMode.class);

    public HuntSettings() {
        marks.add("Deco_Bone_Skulls");
        marks.add("Furniture_Crude_Candle");
        marks.add("Furniture_Flag_Small_Red");
        // V1.2 §2.1's table, the defaults hunt.json repeats.
        rules.put(HuntMode.EASY, new ModeRule(48, 96, 150, 3, 5, 0, -1, -1, true, 12)); // 48: QG-D087, "on the doorstep"
        rules.get(HuntMode.EASY).maxGap = 24;
        // Medium is Easy's distance with the lights off (V1.2 §2.6, 2026-11-16).
        rules.put(HuntMode.MEDIUM, new ModeRule(80, 128, 250, 3, 5, 0, -1, -1, true, 12)); // QG-D087
        rules.put(HuntMode.HARD, new ModeRule(192, 384, 600, 5, 9, 3, 10, 60, false, 16));
        rules.put(HuntMode.EASY_WORDS, new ModeRule(48, 96, 150, 3, 5, 0, -1, -1, true, 12));
        rules.get(HuntMode.EASY_WORDS).maxGap = 24;
        quiet.add("Rock_Sandstone_Red");
        quiet.add("Rock_Slate");
        quiet.add("Rock_Calcite");
        quiet.add("Soil_Clay");
        quiet.add("Rock_Basalt");
    }

    public ModeRule rule(HuntMode m) {
        return rules.get(m);
    }

    /** What the chest holds in a mode: the mode's own list, else the shared one. */
    public List<Item> contents(HuntMode m) {
        List<Item> own = rules.get(m).contents;
        return own.isEmpty() ? contents : own;
    }

    public HuntSettings copy() {
        HuntSettings c = new HuntSettings();
        c.radius = radius;
        c.reachWithin = reachWithin;
        c.glowRange = glowRange;
        c.glowEveryMs = glowEveryMs;
        c.glow = glow;
        c.container = container;
        c.progressiveNote = progressiveNote;
        c.stepsPerPage = stepsPerPage;
        c.marks.clear();
        c.marks.addAll(marks);
        c.markClear = markClear;
        c.quiet.clear();
        c.quiet.addAll(quiet);
        c.quietClear = quietClear;
        c.contents.addAll(contents);
        for (HuntMode m : HuntMode.values()) c.rules.put(m, rules.get(m).copy());
        return c;
    }

    private static final List<String> TOP_KEYS = List.of("schema", "glow", "glowRange", "glowEveryMs", "container",
        "contents", "stepsPerPage", "reachWithin", "modes");
    private static final List<String> RULE_KEYS = List.of("minDistance", "maxDistance", "maxPaces", "checkpointsMin",
        "checkpointsMax", "minEdges", "depthMin", "depthMax", "caveOptional", "recordStep", "contents", "maxGap");

    /**
     * Reads {@code hunt.json} (V1.2 §2.1: the template's numbers): {@code {"schema":1, "glow":..., "modes":{"easy":{...},
     * ...}}}. Keys left out keep their values; unknown keys are refused.
     */
    public HuntSettings load(String jsonText) {
        Map<String, Object> m = Json.parseObject(jsonText);
        for (String k : m.keySet()) {
            if (!TOP_KEYS.contains(k)) throw new Json.ParseException("hunt.json: unknown key " + k);
        }
        glow = Json.str(m, "glow", glow);
        glowRange = (int) Json.num(m, "glowRange", glowRange);
        glowEveryMs = Json.num(m, "glowEveryMs", glowEveryMs);
        container = Json.str(m, "container", container);
        stepsPerPage = (int) Json.num(m, "stepsPerPage", stepsPerPage);
        reachWithin = (int) Json.num(m, "reachWithin", reachWithin);
        if (m.containsKey("contents")) readContents(m.get("contents"), contents, "contents");
        Map<String, Object> modes = Json.obj(m.get("modes"));
        if (m.containsKey("modes") && modes == null) throw new Json.ParseException("hunt.json: modes must be an object");
        if (modes != null) {
            for (Map.Entry<String, Object> e : modes.entrySet()) {
                HuntMode mode = HuntMode.byId(e.getKey());
                if (mode == null) throw new Json.ParseException("hunt.json: unknown mode " + e.getKey());
                Map<String, Object> r = Json.obj(e.getValue());
                if (r == null) throw new Json.ParseException("hunt.json: mode " + e.getKey() + " must be an object");
                for (String k : r.keySet()) {
                    if (!RULE_KEYS.contains(k)) throw new Json.ParseException("hunt.json: unknown key " + e.getKey() + "." + k);
                }
                ModeRule x = rules.get(mode);
                x.minDistance = (int) Json.num(r, "minDistance", x.minDistance);
                x.maxDistance = (int) Json.num(r, "maxDistance", x.maxDistance);
                x.maxPaces = (int) Json.num(r, "maxPaces", x.maxPaces);
                x.checkpointsMin = (int) Json.num(r, "checkpointsMin", x.checkpointsMin);
                x.checkpointsMax = (int) Json.num(r, "checkpointsMax", x.checkpointsMax);
                x.minEdges = (int) Json.num(r, "minEdges", x.minEdges);
                x.depthMin = (int) Json.num(r, "depthMin", x.depthMin);
                x.depthMax = (int) Json.num(r, "depthMax", x.depthMax);
                x.caveOptional = Json.bool(r, "caveOptional", x.caveOptional);
                x.recordStep = (int) Json.num(r, "recordStep", x.recordStep);
                x.maxGap = (int) Json.num(r, "maxGap", x.maxGap);
                if (r.containsKey("contents")) readContents(r.get("contents"), x.contents, e.getKey() + ".contents");
                if (x.minDistance < 0 || x.maxDistance < x.minDistance || x.checkpointsMax < x.checkpointsMin || x.recordStep < 1) {
                    throw new Json.ParseException("hunt.json: mode " + e.getKey() + " has inconsistent numbers");
                }
            }
        }
        return this;
    }

    /** A contents list: {@code [{"item": "Rock_Gem_Ruby", "count": 2}, ...]}; replaces {@code into}. */
    private static void readContents(Object value, List<Item> into, String where) {
        List<Object> list = Json.arr(value);
        if (list == null) throw new Json.ParseException("hunt.json: " + where + " must be a list");
        into.clear();
        for (Object o : list) {
            Map<String, Object> e = Json.obj(o);
            if (e == null) throw new Json.ParseException("hunt.json: " + where + " entries must be objects");
            for (String k : e.keySet()) {
                if (!k.equals("item") && !k.equals("count")) throw new Json.ParseException("hunt.json: unknown key " + where + "." + k);
            }
            String id = Json.str(e, "item", null);
            int n = (int) Json.num(e, "count", 1);
            if (id == null || id.isEmpty() || n < 1) throw new Json.ParseException("hunt.json: " + where + " needs an item and a count of 1 or more");
            into.add(new Item(id, n));
        }
    }

    /**
     * Reads {@code huntmarks.json} ({"schema":1,"marks":[...],"quiet":[...]}): replaces the lists it names. Unknown
     * keys are refused.
     */
    public HuntSettings loadMarks(String jsonText) {
        Map<String, Object> m = Json.parseObject(jsonText);
        for (String k : m.keySet()) {
            if (!k.equals("schema") && !k.equals("marks") && !k.equals("quiet")) throw new Json.ParseException("huntmarks.json: unknown key " + k);
        }
        readList(m, "marks", marks);
        if (m.containsKey("quiet")) readList(m, "quiet", quiet);
        return this;
    }

    private static void readList(Map<String, Object> m, String key, List<String> into) {
        List<Object> list = Json.arr(m.get(key));
        if (list == null) throw new Json.ParseException("huntmarks.json: " + key + " must be a list");
        into.clear();
        for (Object o : list) {
            if (o instanceof String) into.add((String) o);
        }
    }
}
