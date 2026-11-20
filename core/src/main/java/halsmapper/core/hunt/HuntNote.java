package halsmapper.core.hunt;

import halsmapper.core.directions.Directions;
import halsmapper.core.json.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The written directions (design V1.2 §2.3): a title, an author line, and the steps, each tagged with the route
 * node it starts at. With checkpoints, the text grows as they're reached: {@link #unlocked} gives what the note
 * shows after {@code reached} checkpoints, as a body and as pages. The adapter writes these into the note item's
 * metadata (probe P11); core never touches items.
 */
public final class HuntNote {
    public final String title;
    public final String author;
    public final String style;
    /** Step texts, in order, with their route index (-1 for overland steps). */
    public final List<String> steps = new ArrayList<>();
    public final List<Integer> routeIndex = new ArrayList<>();
    public final int stepsPerPage;
    public final boolean progressive;

    public HuntNote(String title, String author, String style, int stepsPerPage, boolean progressive) {
        this.title = title;
        this.author = author;
        this.style = style;
        this.stepsPerPage = Math.max(1, stepsPerPage);
        this.progressive = progressive;
    }

    public static HuntNote of(Directions d, String title, String author, int stepsPerPage, boolean progressive) {
        HuntNote n = new HuntNote(title, author, d.style, stepsPerPage, progressive);
        for (Directions.Step s : d.steps) {
            n.steps.add(s.text);
            n.routeIndex.add(s.routeIndex);
        }
        return n;
    }

    /**
     * The steps shown once {@code reached} checkpoints are behind the hunter: everything overland, and every
     * underground step up to and including the next checkpoint's node. All steps when not progressive or when
     * every checkpoint is reached.
     */
    public List<String> unlocked(List<Hunt.Checkpoint> checkpoints, int reached) {
        List<String> out = new ArrayList<>();
        int limit = !progressive || reached >= checkpoints.size() ? Integer.MAX_VALUE : checkpoints.get(reached).routeIndex;
        for (int i = 0; i < steps.size(); i++) {
            int ri = routeIndex.get(i);
            if (ri <= limit) out.add((out.size() + 1) + ". " + steps.get(i));
            else break;
        }
        return out;
    }

    /** The unlocked text as one body, a line per step. */
    public String body(List<Hunt.Checkpoint> checkpoints, int reached) {
        return String.join("\n", unlocked(checkpoints, reached));
    }

    /** The unlocked text as pages of {@link #stepsPerPage} steps. */
    public List<String> pages(List<Hunt.Checkpoint> checkpoints, int reached) {
        List<String> u = unlocked(checkpoints, reached);
        List<String> pages = new ArrayList<>();
        for (int i = 0; i < u.size(); i += stepsPerPage) {
            pages.add(String.join("\n", u.subList(i, Math.min(u.size(), i + stepsPerPage))));
        }
        return pages;
    }

    /** What the note item carries after {@code reached} checkpoints (P11: title, body, pages, style). */
    public Map<String, Object> metadata(String huntId, List<Hunt.Checkpoint> checkpoints, int reached) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hunt", huntId);
        m.put("title", title);
        m.put("author", author);
        m.put("style", style);
        m.put("body", body(checkpoints, reached));
        m.put("pages", new ArrayList<Object>(pages(checkpoints, reached)));
        return m;
    }

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", title);
        m.put("author", author);
        m.put("style", style);
        m.put("stepsPerPage", (long) stepsPerPage);
        m.put("progressive", progressive);
        List<Object> st = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("text", steps.get(i));
            s.put("routeIndex", (long) (int) routeIndex.get(i));
            st.add(s);
        }
        m.put("steps", st);
        return m;
    }

    public static HuntNote fromJson(Object o) {
        Map<String, Object> m = Json.obj(o);
        if (m == null) return null;
        HuntNote n = new HuntNote(Json.str(m, "title", ""), Json.str(m, "author", ""), Json.str(m, "style", Directions.DETAILED),
            (int) Json.num(m, "stepsPerPage", 4), Json.bool(m, "progressive", true));
        List<Object> st = Json.arr(m.get("steps"));
        if (st != null) {
            for (Object x : st) {
                Map<String, Object> s = Json.obj(x);
                if (s == null) continue;
                n.steps.add(Json.str(s, "text", ""));
                n.routeIndex.add((int) Json.num(s, "routeIndex", -1));
            }
        }
        return n;
    }
}
