package halsmapper.core.path;

import halsmapper.core.network.Edge;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Articulation points and bridges of the node graph (design V1.1 §6), by Tarjan's low-link method, treating
 * every edge as two-way (a drop still joins two places). Nodes are visited in id order and edges in id order,
 * so the output is the same every run. Each cut says how many nodes it separates from the larger part:
 * "closing this tunnel cuts off 6 chambers".
 */
public final class Chokepoints {
    private Chokepoints() {}

    /** A node or edge whose removal splits its part of the network. */
    public static final class Cut {
        /** A node id (articulation point) or an edge id (bridge). */
        public final String id;
        public final boolean isEdge;
        /** Nodes cut off from the largest remaining part, in id order. */
        public final List<String> cutOff;

        Cut(String id, boolean isEdge, List<String> cutOff) {
            this.id = id;
            this.isEdge = isEdge;
            this.cutOff = cutOff;
        }

        public int count() {
            return cutOff.size();
        }

        @Override
        public String toString() {
            return (isEdge ? "bridge " : "node ") + id + " cuts off " + cutOff.size();
        }
    }

    public static final class Result {
        /** Articulation points, in id order. */
        public final List<Cut> nodes = new ArrayList<>();
        /** Bridges, in id order. */
        public final List<Cut> edges = new ArrayList<>();
    }

    public static Result find(Network net) {
        State s = new State(net);
        for (Node n : net.nodes()) {
            if (!s.disc.containsKey(n.id)) s.component(n.id);
        }
        Result r = new Result();
        for (String id : new TreeSet<>(s.nodeCuts.keySet())) r.nodes.add(s.nodeCuts.get(id));
        for (String id : new TreeSet<>(s.edgeCuts.keySet())) r.edges.add(s.edgeCuts.get(id));
        return r;
    }

    private static final class State {
        final Network net;
        final Map<String, Integer> disc = new HashMap<>();
        final Map<String, Integer> low = new HashMap<>();
        final Map<String, Integer> exit = new HashMap<>();
        /** Nodes in discovery order; a subtree is a contiguous run of it. */
        final List<String> order = new ArrayList<>();
        final Map<String, Cut> nodeCuts = new HashMap<>();
        final Map<String, Cut> edgeCuts = new HashMap<>();
        int time;

        State(Network net) {
            this.net = net;
        }

        /** Iterative DFS of one connected part (no recursion, so a long tunnel chain can't overflow the stack). */
        void component(String root) {
            int start = order.size();
            List<String> stackNode = new ArrayList<>();
            List<String> stackVia = new ArrayList<>();
            List<Integer> stackNext = new ArrayList<>();
            Map<String, List<Edge>> adj = new HashMap<>();
            visit(root, stackNode, stackVia, stackNext, adj, null);
            Map<String, String> parent = new HashMap<>();
            Map<String, String> parentEdge = new HashMap<>();
            while (!stackNode.isEmpty()) {
                int top = stackNode.size() - 1;
                String u = stackNode.get(top);
                List<Edge> es = adj.get(u);
                int k = stackNext.get(top);
                if (k < es.size()) {
                    stackNext.set(top, k + 1);
                    Edge e = es.get(k);
                    if (e.id.equals(stackVia.get(top))) continue;
                    String v = e.other(u);
                    if (v.equals(u)) continue;
                    if (!disc.containsKey(v)) {
                        parent.put(v, u);
                        parentEdge.put(v, e.id);
                        visit(v, stackNode, stackVia, stackNext, adj, e.id);
                    } else if (disc.get(v) < low.get(u)) {
                        low.put(u, disc.get(v));
                    }
                } else {
                    stackNode.remove(top);
                    stackVia.remove(top);
                    stackNext.remove(top);
                    exit.put(u, order.size());
                    String p = parent.get(u);
                    if (p != null && low.get(u) < low.get(p)) low.put(p, low.get(u));
                }
            }
            int size = order.size() - start;
            // Cuts, now that every subtree's extent is known.
            for (int i = start; i < order.size(); i++) {
                String u = order.get(i);
                List<List<String>> parts = new ArrayList<>();
                for (int j = i + 1; j < exit.get(u); ) {
                    String v = order.get(j);
                    if (u.equals(parent.get(v))) {
                        if (low.get(v) > disc.get(u)) {
                            List<String> side = subtree(v);
                            List<String> other = new ArrayList<>();
                            for (int q = start; q < start + size; q++) {
                                if (!side.contains(order.get(q))) other.add(order.get(q));
                            }
                            String eid = parentEdge.get(v);
                            List<List<String>> two = new ArrayList<>();
                            two.add(side);
                            two.add(other);
                            edgeCuts.put(eid, new Cut(eid, true, cutOff(two)));
                        }
                        if (low.get(v) >= disc.get(u)) {
                            parts.add(subtree(v));
                        }
                        j = exit.get(v);
                    } else {
                        j++;
                    }
                }
                boolean isRoot = i == start;
                boolean articulation = isRoot ? parts.size() >= 2 : !parts.isEmpty();
                if (!articulation) continue;
                List<String> rest = new ArrayList<>();
                if (!isRoot) {
                    for (int q = start; q < start + size; q++) {
                        String w = order.get(q);
                        if (w.equals(u)) continue;
                        boolean in = false;
                        for (List<String> part : parts) {
                            if (part.contains(w)) {
                                in = true;
                                break;
                            }
                        }
                        if (!in) rest.add(w);
                    }
                    parts.add(rest);
                }
                nodeCuts.put(u, new Cut(u, false, cutOff(parts)));
            }
        }

        private void visit(String u, List<String> stackNode, List<String> stackVia, List<Integer> stackNext,
                           Map<String, List<Edge>> adj, String via) {
            disc.put(u, time);
            low.put(u, time);
            time++;
            order.add(u);
            adj.put(u, net.edgesAt(u));
            stackNode.add(u);
            stackVia.add(via);
            stackNext.add(0);
        }

        private List<String> subtree(String v) {
            return new ArrayList<>(order.subList(order.indexOf(v), exit.get(v)));
        }
    }

    /**
     * Every part but the main one, as sorted ids. The main part is the largest; between equals, the one holding
     * the smallest id.
     */
    static List<String> cutOff(List<List<String>> parts) {
        int main = 0;
        String mainMin = new TreeSet<>(parts.get(0)).first();
        for (int q = 1; q < parts.size(); q++) {
            List<String> p = parts.get(q);
            if (p.isEmpty()) continue;
            String min = new TreeSet<>(p).first();
            int a = p.size(), b = parts.get(main).size();
            if (a > b || (a == b && min.compareTo(mainMin) < 0)) {
                main = q;
                mainMin = min;
            }
        }
        TreeSet<String> out = new TreeSet<>();
        for (int q = 0; q < parts.size(); q++) {
            if (q != main) out.addAll(parts.get(q));
        }
        return new ArrayList<>(out);
    }
}
