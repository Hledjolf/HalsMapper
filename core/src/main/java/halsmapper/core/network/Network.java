package halsmapper.core.network;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeMap;

/**
 * Nodes and edges for an area. Kept in id order so every walk over it is deterministic. The void analyzer
 * and the room analyzer write it; PathFinder, chokepoints, describers and the export read it.
 */
public final class Network {
    private final TreeMap<String, Node> nodes = new TreeMap<>();
    private final TreeMap<String, Edge> edges = new TreeMap<>();

    public Node add(Node n) {
        nodes.put(n.id, n);
        return n;
    }

    /** Adds an edge and records it in both ends' exits. Both nodes must already be present. */
    public Edge add(Edge e) {
        Node a = nodes.get(e.from), b = nodes.get(e.to);
        if (a == null || b == null) throw new IllegalArgumentException("edge " + e.id + " names a missing node");
        edges.put(e.id, e);
        if (!a.exits.contains(e.id)) a.exits.add(e.id);
        if (!b.exits.contains(e.id)) b.exits.add(e.id);
        return e;
    }

    public Node node(String id) {
        return nodes.get(id);
    }

    public Edge edge(String id) {
        return edges.get(id);
    }

    public Collection<Node> nodes() {
        return nodes.values();
    }

    public Collection<Edge> edges() {
        return edges.values();
    }

    /** Removes an edge and its entries in both ends' exits. */
    public void removeEdge(String id) {
        Edge e = edges.remove(id);
        if (e == null) return;
        Node a = nodes.get(e.from), b = nodes.get(e.to);
        if (a != null) a.exits.remove(id);
        if (b != null) b.exits.remove(id);
    }

    /** Removes a node and every edge touching it. */
    public void removeNode(String id) {
        Node n = nodes.get(id);
        if (n == null) return;
        for (String e : new ArrayList<>(n.exits)) removeEdge(e);
        nodes.remove(id);
    }

    /** Edges at a node, in id order. */
    public List<Edge> edgesAt(String nodeId) {
        List<Edge> out = new ArrayList<>();
        Node n = nodes.get(nodeId);
        if (n == null) return out;
        List<String> ids = new ArrayList<>(n.exits);
        java.util.Collections.sort(ids);
        for (String id : ids) out.add(edges.get(id));
        return out;
    }

    public int nodeCount() {
        return nodes.size();
    }

    public int edgeCount() {
        return edges.size();
    }
}
