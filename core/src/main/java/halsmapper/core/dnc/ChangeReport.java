package halsmapper.core.dnc;

import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;

/** What a Detect New Construction job found: sentences nearest first, notices, and each chunk's outcome. */
public final class ChangeReport {
    /** A chunk's outcome. */
    public enum ChunkStatus {
        /** Compared against a trusted baseline. */
        COMPARED,
        /** Not loaded; not checked (1.0 scans loaded chunks only). */
        NOT_LOADED,
        /** The generator no longer makes this chunk as it was made, and no fallback had it (§6.1 step 2). */
        BASELINE_CHANGED,
        /** The world's generation version changed and the old one can't be used (§6.1 step 0), no fallback. */
        OBSCURED,
        /** The generator failed or timed out, and no fallback had it (§6.1 step 3). */
        CANT_TELL
    }

    public static final class ChunkResult {
        public final int cx;
        public final int cz;
        public final ChunkStatus status;
        /** Where the baseline came from (COMPARED only), else null. */
        public final BaselineColumn.From from;

        public ChunkResult(int cx, int cz, ChunkStatus status, BaselineColumn.From from) {
            this.cx = cx;
            this.cz = cz;
            this.status = status;
            this.from = from;
        }

        @Override
        public String toString() {
            return cx + "," + cz + " " + status + (from == null ? "" : " (" + from + ")");
        }
    }

    /** One reported change. */
    public static final class Line {
        public final Cluster cluster;
        public final String text;
        /** Section band relative to the player's: 0 = the player's own, +1 above, -1 below. */
        public final int band;
        /** Straight-line paces from the player to the cluster's centroid. */
        public final int distance;

        public Line(Cluster cluster, String text, int band, int distance) {
            this.cluster = cluster;
            this.text = text;
            this.band = band;
            this.distance = distance;
        }

        /** The spot a marker would go (the centroid). */
        public Pos pos() {
            return cluster.centroid;
        }

        @Override
        public String toString() {
            return text;
        }
    }

    public final String player;
    public final Pos from;
    /** True when nothing could be compared because the world's generation changed (step 0, no fallback). */
    public boolean worldObscured;
    /** Notices in the game's voice, each at most once, in the order first raised. */
    public final List<String> notices = new ArrayList<>();
    /** Changes, nearest first (ties by band, then position). */
    public final List<Line> lines = new ArrayList<>();
    public final List<ChunkResult> chunks = new ArrayList<>();
    public final List<Cluster> clusters = new ArrayList<>();
    /** Every changed cell (for 1.1's room analyzer: {@link ChangeSet#isBuilt}). */
    public final ChangeSet changes;

    public ChangeReport(String player, Pos from, ChangeSet changes) {
        this.player = player;
        this.from = from;
        this.changes = changes;
    }

    public void notice(String text) {
        if (!notices.contains(text)) notices.add(text);
    }

    public ChunkStatus status(int cx, int cz) {
        for (ChunkResult r : chunks) {
            if (r.cx == cx && r.cz == cz) return r.status;
        }
        return null;
    }

    /** Lines grouped by band in the layer order (0, +1, -1, +2, -2, ...), nearest first within each. */
    public List<List<Line>> byBand() {
        TreeMap<Integer, List<Line>> groups = new TreeMap<>();
        for (Line l : lines) {
            int k = l.band > 0 ? l.band * 2 - 1 : -l.band * 2;
            groups.computeIfAbsent(k, x -> new ArrayList<>()).add(l);
        }
        return new ArrayList<>(groups.values());
    }

    /** The sentences only, nearest first. */
    public List<String> texts() {
        List<String> out = new ArrayList<>();
        for (Line l : lines) out.add(l.text);
        return Collections.unmodifiableList(out);
    }
}
