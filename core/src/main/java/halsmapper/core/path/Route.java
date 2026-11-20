package halsmapper.core.path;

import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.List;

/**
 * A route over the network (design V1.1 §3): the node and edge sequence, the polyline, totals, and per node
 * the heading of arrival and of leaving (what the path describer needs).
 */
public final class Route {
    /** Node ids, start to end. */
    public final List<String> nodes = new ArrayList<>();
    /** Edge ids, one fewer than nodes. */
    public final List<String> edges = new ArrayList<>();
    /** For each edge in {@link #edges}: true when walked from its {@code to} end to its {@code from} end. */
    public final List<Boolean> reversed = new ArrayList<>();
    /** The way, start to end, without repeated points. */
    public final List<Pos> polyline = new ArrayList<>();
    /** One per node. */
    public final List<Step> steps = new ArrayList<>();
    public int length;
    public int climb;
    public int drop;
    public int swimLength;
    /** The search cost (length plus the penalties of {@link PathOptions}). */
    public double cost;
    /** Uses at least one provisional edge or node: "the route may continue into unexplored ground". */
    public boolean provisional;

    /** A node on the route. Headings are degrees clockwise from north, -1 where there is none. */
    public static final class Step {
        public final String node;
        /** The edge taken from here, null at the end. */
        public final String edge;
        public final int arrivalHeading;
        public final int leavingHeading;

        public Step(String node, String edge, int arrivalHeading, int leavingHeading) {
            this.node = node;
            this.edge = edge;
            this.arrivalHeading = arrivalHeading;
            this.leavingHeading = leavingHeading;
        }

        @Override
        public String toString() {
            return node + " in " + arrivalHeading + " out " + leavingHeading;
        }
    }
}
