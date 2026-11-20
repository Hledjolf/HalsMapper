package halsmapper.core.directions;

import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A route as directions in words (design V1.2 §1.6): numbered steps, each with the place it starts at, plus a
 * summary. Text is plain sentences without numbers; {@link #numbered()} adds them.
 */
public final class Directions {
    public static final String DETAILED = "detailed";
    public static final String TERSE = "terse";
    public static final String RIDDLE = "riddle";
    public static final String FROM_START = "fromStart";
    public static final String FROM_HERE = "fromHere";

    /** One step. {@code nodeId} and {@code edgeId} are null when the step isn't tied to one (overland, merged). */
    public static final class Step {
        public final String text;
        public final String nodeId;
        public final String edgeId;
        public final Pos pos;
        /** Index of the route node this step starts at (0 = the first underground node); -1 for overland steps. */
        public final int routeIndex;

        public Step(String text, String nodeId, String edgeId, Pos pos, int routeIndex) {
            this.text = text;
            this.nodeId = nodeId;
            this.edgeId = edgeId;
            this.pos = pos;
            this.routeIndex = routeIndex;
        }

        @Override
        public String toString() {
            return text;
        }
    }

    public final List<Step> steps = new ArrayList<>();
    public String summary;
    /** Underground route length plus overland length, in blocks. */
    public int length;
    public String style;

    /** "1. ...", "2. ..." each on its own line. */
    public List<String> numbered() {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) out.add((i + 1) + ". " + steps.get(i).text);
        return out;
    }

    /** All steps as one paragraph (riddles read better that way). */
    public String paragraph() {
        StringBuilder b = new StringBuilder();
        for (Step s : steps) {
            if (b.length() > 0) b.append(' ');
            b.append(s.text);
        }
        return b.toString();
    }

    /** The contract's describeRoute result shape (contract-places.md §6). */
    public Map<String, Object> toJson(String world, String lang) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Object> list = new ArrayList<>();
        for (Step s : steps) {
            Map<String, Object> sm = new LinkedHashMap<>();
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("text", s.text);
            t.put("lang", lang);
            sm.put("text", t);
            if (s.pos != null) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("world", world);
                p.put("x", (long) s.pos.x);
                p.put("y", (long) s.pos.y);
                p.put("z", (long) s.pos.z);
                sm.put("pos", p);
            }
            if (s.nodeId != null) sm.put("nodeId", s.nodeId);
            if (s.edgeId != null) sm.put("edgeId", s.edgeId);
            list.add(sm);
        }
        m.put("steps", list);
        Map<String, Object> sum = new LinkedHashMap<>();
        sum.put("text", summary);
        sum.put("lang", lang);
        m.put("summary", sum);
        m.put("length", (long) length);
        return m;
    }
}
