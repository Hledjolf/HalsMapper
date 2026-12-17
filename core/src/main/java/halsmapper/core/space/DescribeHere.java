package halsmapper.core.space;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.describe.Fact;
import halsmapper.core.describe.SiteContext;
import halsmapper.core.describe.SiteDescriber;
import halsmapper.core.geom.Pos;
import halsmapper.core.lang.Lang;
import halsmapper.core.network.Node;
import halsmapper.core.network.NodeType;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * "Describe here" (V1.0 §7): describes the open space at a position in one sentence, from a flood fill, for ground
 * the survey hasn't reached. What it mentions is decided by {@link SiteDescriber}, as for a surveyed place.
 *
 * <p>Styles: {@code detailed} (shape plus up to two facts) and {@code terse} (shape only).
 */
public final class DescribeHere {
    public static final class Description {
        public final String text;
        public final String shape;
        public final List<Fact> facts;
        public final int cells;
        /** The shape's words with their article, for a sentence that says more: "a large, low chamber". */
        public final String lead;

        Description(String text, String shape, List<Fact> facts, int cells, String lead) {
            this.lead = lead;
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
        // Under cover, the fill stops at the open sky: from just inside a cave mouth it ran out and called the place
        // open ground (1.0.1 playtest: under a dirt layer, described as if standing on top of it).
        boolean sky = heights.outside(start.x, start.y, start.z);
        FloodFill.Options opt = new FloodFill.Options().standingAt(heights, start);
        if (!sky) opt.filter((x, y, z) -> !heights.outside(x, y, z));
        FloodFill.Result fill = FloodFill.fill(heights, start, opt);
        if (fill.size() == 0) return null;
        SpaceFacts sf = SpaceFacts.of(v, fill);

        int n = fill.size();
        String size = fill.truncated ? "huge" : n < 60 ? "small" : n < 600 ? "medium" : "large";

        String shape;
        if (sky) {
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
        if (!"terse".equals(style)) facts = salient(v, sf, region, lang, start);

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
            if (f.kind == Fact.Kind.POOL) {
                parts.add(lang.get("describe.fact.fluid", "fluid", fluidName(f.key)));
            } else if (f.kind == Fact.Kind.FURNISHING || clutter(v, f.key)) {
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
        all.add(new Fact(Fact.Kind.SHAPE, shape, 1, 0, null));
        all.addAll(facts);
        return new Description(text, shape, all, n, shape.equals("outdoors") ? shapeWords : lang.get("describe.lead", "lead", lead));
    }

    /**
     * The facts to mention, by the site describer's rules (V1.1 §4.1): the filled space stands in for a node. Loose
     * blocks count from two up, and only clutter, lights and containers.
     */
    private static List<Fact> salient(WorldView v, SpaceFacts sf, Map<String, Integer> region, Lang lang, Pos at) {
        Node n = new Node("here", NodeType.CHAMBER, at);
        n.exposed.putAll(sf.exposed);
        n.fluids.putAll(sf.fluids);
        for (Map.Entry<String, Integer> e : sf.contents.entrySet()) {
            if (e.getValue() >= 2 && clutter(v, e.getKey())) n.furnishings.put(e.getKey(), e.getValue());
        }
        SiteContext ctx = new SiteContext();
        ctx.region.putAll(region);
        ctx.oresWithoutRegion = true;
        return new SiteDescriber(lang, v.blocks()).top(n, ctx);
    }

    private static boolean clutter(WorldView v, String key) {
        BlockInfo b = v.blocks().byKey(key);
        return b != null && (b.cls == BlockClass.CLUTTER || b.cls == BlockClass.LIGHT || b.cls == BlockClass.CONTAINER);
    }

    /** A block's display name for the middle of a sentence: lower case, underscores as spaces. */
    public static String blockName(WorldView v, String key) {
        return halsmapper.core.find.Names.spoken(v.blocks(), key);
    }

    public static String fluidName(String key) {
        return key.replace('_', ' ').toLowerCase(Locale.ROOT);
    }
}
