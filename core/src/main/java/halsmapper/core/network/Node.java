package halsmapper.core.network;

import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * A place in the network (V1.1 §2.7): a chamber, junction, dead end, entrance, surface stand-in, ravine or
 * built room. Ids are stable however the work was split: {@code <world>:<owner cx>:<owner cz>:<type>:<x>,<y>,<z>}.
 */
public final class Node {
    public final String id;
    public NodeType type;
    /** Peak (chambers), the cell (junctions, dead ends, entrances), or a floor spot (rooms). */
    public Pos pos;
    /** A floor cell a player can stand on, nearest {@link #pos}; null if none was found. */
    public Pos floor;
    /** Chambers: inscribed radius at the peak, in whole blocks. */
    public int radius;
    /** Chambers: an elongated room ("long chamber", V1.1 §2.3). */
    public boolean hall;
    public final Box bounds = new Box();
    public int floorArea;
    public int ceilingMin;
    public int ceilingMax;
    /** Principal axes' lengths in blocks, longest first (0 when not computed). */
    public final int[] axes = new int[3];
    /** Exposed blocks on the boundary, by block key. Sorted, for deterministic output. */
    public final TreeMap<String, Integer> exposed = new TreeMap<>();
    /** Fluids touching the space, by fluid key (cell counts). */
    public final TreeMap<String, Integer> fluids = new TreeMap<>();
    /** Rooms: furnishings inside, by block key. */
    public final TreeMap<String, Integer> furnishings = new TreeMap<>();
    public String environment;
    /** Touches cells within the distance cap of an unknown (unloaded) cell (V1.1 §2.5). */
    public boolean provisional;
    /** Edge ids leaving this node, in a deterministic order. */
    public final List<String> exits = new ArrayList<>();
    /** Depth of {@link #pos} below the surface heightmap, in blocks (0 at or above it). */
    public int depth;

    public Node(String id, NodeType type, Pos pos) {
        this.id = id;
        this.type = type;
        this.pos = pos;
    }

    @Override
    public String toString() {
        return type.id() + "@" + pos + (provisional ? "?" : "");
    }
}
