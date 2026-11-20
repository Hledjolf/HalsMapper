package halsmapper.core.network;

import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.List;

/** A way between two nodes (V1.1 §2.7). Undirected unless {@link EdgeKind#oneWay()} (from = top). */
public final class Edge {
    public final String id;
    public final String from;
    public final String to;
    public EdgeKind kind;
    /** Along the skeleton, in blocks. */
    public int length;
    /** Clear width in blocks: the minimum and mean distance-field diameter along it. */
    public int widthMin;
    public int widthMean;
    /** Total climb up and drop down going from {@link #from} to {@link #to}, in blocks. */
    public int climb;
    public int drop;
    /** Largest single vertical step along it, in blocks. */
    public int steepestStep;
    /**
     * Falls along it, going from {@link #from} to {@link #to}: where the floor gives out ({@link #dropAt}) and how far
     * down the next floor is ({@link #dropBy}), for falls of {@link #FALL_BLOCKS} or more. Playtest 2026-11-16: a
     * 9-block drop inside a tunnel was worded "go down the slope". Such an edge can't be walked back the other way.
     */
    public final List<Pos> dropAt = new ArrayList<>();
    public final List<Integer> dropBy = new ArrayList<>();
    /** The same, walking it the other way, from {@link #to} to {@link #from}. */
    public final List<Pos> backDropAt = new ArrayList<>();
    public final List<Integer> backDropBy = new ArrayList<>();
    public static final int FALL_BLOCKS = 3;

    /** The biggest fall along it going from {@link #from} to {@link #to}; 0 when none. */
    public int biggestFall() {
        return biggestFall(true);
    }

    /** The biggest fall walking it forward (from {@link #from}) or back (from {@link #to}); 0 when none. */
    public int biggestFall(boolean forward) {
        int m = 0;
        for (int d : forward ? dropBy : backDropBy) m = Math.max(m, d);
        return m;
    }
    public boolean wet;
    public boolean hazard;
    public boolean provisional;
    /** Mostly open to the sky in a narrow cut below the surrounding ground (V1.1 §2.4, "Ravines"). */
    public boolean ravine;
    /** Headings (degrees) leaving {@link #from} and arriving at {@link #to}. */
    public int headingFrom;
    public int headingTo;
    /** A point every 4 blocks, from {@link #from} to {@link #to}, ends included. */
    public final List<Pos> polyline = new ArrayList<>();
    /**
     * Exposed blocks along it, by key: the top {@link #BOUNDARY_KEYS} by count (V1.1 §2.7), for "lined with moss"
     * and for picking exits by landmark (V1.2 §1.3). Sorted by key.
     */
    public final java.util.TreeMap<String, Integer> boundary = new java.util.TreeMap<>();
    public static final int BOUNDARY_KEYS = 8;

    /** Keeps only the top {@link #BOUNDARY_KEYS} keys of a count map by count, ties by key, into {@link #boundary}. */
    public void setBoundary(java.util.Map<String, Integer> counts) {
        java.util.List<java.util.Map.Entry<String, Integer>> all = new java.util.ArrayList<>(counts.entrySet());
        all.sort((x, y) -> {
            int c = Integer.compare(y.getValue(), x.getValue());
            return c != 0 ? c : x.getKey().compareTo(y.getKey());
        });
        boundary.clear();
        for (int i = 0; i < all.size() && i < BOUNDARY_KEYS; i++) boundary.put(all.get(i).getKey(), all.get(i).getValue());
    }

    /** Doors and openings: where and which way it faces (degrees). */
    public Pos portal;
    public int facing;

    public Edge(String id, String from, String to, EdgeKind kind) {
        this.id = id;
        this.from = from;
        this.to = to;
        this.kind = kind;
    }

    /** The node at the other end. */
    public String other(String node) {
        return node.equals(from) ? to : from;
    }

    @Override
    public String toString() {
        return kind.id() + " " + from + " -> " + to + " (" + length + ")";
    }
}
