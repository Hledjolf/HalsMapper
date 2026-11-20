package halsmapper.core.space;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * "Describe here" (V1.0 §7): describes the open space at a position in one sentence, from the flood fill, by the
 * salience rules of V1.1 §4.1 (a first cut). Deterministic: ties break by key.
 *
 * <p>Styles: {@code detailed} (shape plus up to two facts) and {@code terse} (shape only).
 */
public final class DescribeHere {
    /** One thing the text mentions (contract §6 {@code facts}). */
    public static final class Fact {
        public final String kind;
        public final String key;
        final double score;

        Fact(String kind, String key, double score) {
            this.kind = kind;
            this.key = key;
            this.score = score;
        }
    }

    public static final class Description {
        public final String text;
        public final String shape;
        public final List<Fact> facts;
        public final int cells;

        Description(String text, String shape, List<Fact> facts, int cells) {
            this.text = text;
            this.shape = shape;
            this.facts = facts;
            this.cells = cells;
        }
    }

    private DescribeHere() {}

    /**
     * Describes the space at {@code at} (the player's feet; one block up is tried when that cell isn't open).
     * {@code region}: exposed-block counts by key for the surrounding region (the inventory's histogram), or an
     * empty map. Null when there's no open space there.
     */
    public static Description describe(Heights heights, Pos at, Map<String, Integer> region, Lang lang, String style) {
        WorldView v = heights.view();
        Pos start = at;
        if (!v.isOpen(start.x, start.y, start.z)) start = at.offset(0, 1, 0);
        FloodFill.Result fill = FloodFill.fill(heights, start, new FloodFill.Options());
        if (fill.size() == 0) return null;
        SpaceFacts sf = SpaceFacts.of(v, fill);

        int n = fill.size();
        String size = fill.truncated ? "huge" : n < 60 ? "small" : n < 600 ? "medium" : "large";

        int outside = 0;
        for (Pos c : fill.cells) {
            if (heights.outside(c.x, c.y, c.z)) outside++;
        }
        String shape;
        if (outside * 10 >= n * 3) {
            shape = "outdoors";
        } else {
            int lx = fill.bounds.sizeX(), lz = fill.bounds.sizeZ();
            int lng = Math.max(lx, lz), shrt = Math.min(lx, lz);
            shape = lng >= 3 * shrt && shrt <= 5 ? "tunnel" : "chamber";
        }

        // Mean ceiling over floored cells: open fill cells straight up from the floor cell.
        String ceiling = null;
        if (!shape.equals("outdoors")) {
            long sum = 0;
            int cols = 0;
            for (Pos c : fill.cells) {
                if (!v.isFilled(c.x, c.y - 1, c.z)) continue;
                int h = 0;
                while (h < 32 && fill.contains(c.x, c.y + h, c.z)) h++;
                sum += h;
                cols++;
            }
            if (cols > 0) {
                double mean = (double) sum / cols;
                if (mean < 3) ceiling = "low";
                else if (mean >= 8) ceiling = "tall";
            }
        }

        List<Fact> facts = new ArrayList<>();
        if (!"terse".equals(style)) facts = salient(v, sf, region);

        StringBuilder adj = new StringBuilder();
        if (!size.equals("medium")) adj.append(lang.get("describe.size." + size));
        if (ceiling != null) {
            if (adj.length() > 0) adj.append(", ");
            adj.append(lang.get("describe.ceiling." + ceiling));
        }
        String shapeWords = lang.get("describe.shape." + shape);
        String lead = adj.length() == 0 ? shapeWords : adj + " " + shapeWords;
        List<String> parts = new ArrayList<>();
        for (Fact f : facts) {
            if (f.kind.equals("fluid")) {
                parts.add(lang.get("describe.fact.fluid", "fluid", fluidName(f.key)));
            } else if (f.kind.equals("clutter")) {
                parts.add(lang.get("describe.fact.clutter", "block", blockName(v, f.key)));
            } else {
                parts.add(lang.get("describe.fact.block", "block", blockName(v, f.key)));
            }
        }
        String with = parts.isEmpty() ? "" : lang.get("describe.with", "facts", lang.list(parts));
        String text = lang.get(shape.equals("outdoors") ? "describe.sentence.outdoors" : "describe.sentence",
            "lead", lead, "with", with);
        text = Lang.capitalize(text);

        List<Fact> all = new ArrayList<>();
        all.add(new Fact("shape", shape, 0));
        all.addAll(facts);
        return new Description(text, shape, all, n);
    }

    /** The top two facts by V1.1 §4.1's scores (shape is always mentioned and isn't counted here). */
    static List<Fact> salient(WorldView v, SpaceFacts sf, Map<String, Integer> region) {
        List<Fact> cands = new ArrayList<>();
        long regionTotal = 0;
        for (Integer c : region.values()) regionTotal += c;
        for (Map.Entry<String, Integer> e : sf.exposed.entrySet()) {
            int c = e.getValue();
            if (c < 6) continue;
            BlockInfo b = v.blocks().byKey(e.getKey());
            BlockClass cls = b == null ? BlockClass.OTHER : b.cls;
            double ratio;
            Integer rc = region.get(e.getKey());
            if (regionTotal == 0 || sf.exposedTotal == 0) ratio = cls == BlockClass.ORE ? 3 : 1;
            else if (rc == null || rc == 0) ratio = 10;
            else ratio = ((double) c / sf.exposedTotal) / ((double) rc / regionTotal);
            if (cls == BlockClass.ORE) ratio = Math.max(ratio, 3);
            if (ratio < 3) continue;
            double mult = cls == BlockClass.ORE || cls == BlockClass.LIGHT || cls == BlockClass.CONTAINER ? 2 : 1;
            boolean clutterish = cls == BlockClass.CLUTTER || cls == BlockClass.CONTAINER || cls == BlockClass.LIGHT;
            cands.add(new Fact(clutterish ? "clutter" : "block", e.getKey(), Math.min(ratio, 10) * mult));
        }
        for (Map.Entry<String, Integer> e : sf.fluids.entrySet()) {
            if (e.getValue() < 4) continue;
            double s = e.getKey().toLowerCase(Locale.ROOT).indexOf("lava") >= 0 ? 15 : 5;
            cands.add(new Fact("fluid", e.getKey(), s));
        }
        for (Map.Entry<String, Integer> e : sf.contents.entrySet()) {
            if (e.getValue() < 2) continue;
            BlockInfo b = v.blocks().byKey(e.getKey());
            if (b == null) continue;
            if (b.cls == BlockClass.CLUTTER || b.cls == BlockClass.LIGHT || b.cls == BlockClass.CONTAINER) {
                cands.add(new Fact("clutter", e.getKey(), b.cls == BlockClass.CLUTTER ? 4 : 8));
            }
        }
        // Highest score first, then key order; one fact per key.
        cands.sort((a, b) -> a.score != b.score ? Double.compare(b.score, a.score) : a.key.compareTo(b.key));
        List<Fact> out = new ArrayList<>();
        for (Fact f : cands) {
            boolean dup = false;
            for (Fact o : out) dup |= o.key.equals(f.key);
            if (!dup) out.add(f);
            if (out.size() == 2) break;
        }
        return out;
    }

    /** A block's display name for the middle of a sentence: lower case, underscores as spaces. */
    public static String blockName(WorldView v, String key) {
        BlockInfo b = v.blocks().byKey(key);
        String name = b == null ? key : b.displayName;
        return name.replace('_', ' ').toLowerCase(Locale.ROOT);
    }

    public static String fluidName(String key) {
        return key.replace('_', ' ').toLowerCase(Locale.ROOT);
    }
}
