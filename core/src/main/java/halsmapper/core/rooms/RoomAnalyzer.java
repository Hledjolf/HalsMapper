package halsmapper.core.rooms;

import halsmapper.core.blocks.BlockClass;
import halsmapper.core.blocks.BlockInfo;
import halsmapper.core.blocks.BlockTable;
import halsmapper.core.geom.Box;
import halsmapper.core.geom.Pos;
import halsmapper.core.network.Edge;
import halsmapper.core.network.EdgeKind;
import halsmapper.core.network.Network;
import halsmapper.core.network.Node;
import halsmapper.core.network.NodeType;
import halsmapper.core.path.PathFinder;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The room analyzer for constructed areas (design V1.1 §2.6). Copies an area (plus a margin) out of the world
 * one layer per grain, then works on the copy:
 * <ol>
 *   <li><b>Constructed cells:</b> built blocks are at least 20% of the filled cells in the 5x5x5 window around
 *       the cell (light blocks don't count). Positions Detect New Construction says were placed count as built,
 *       and as walls if they block movement. Zones are those cells dilated by 2.</li>
 *   <li><b>Walls</b> are structural blocks only; furnishings, containers, clutter and lights are open contents.
 *       Doors are neither: they're portals.</li>
 *   <li><b>Roofed</b> open cells have a structural block above within 12 cells, looking up through contents
 *       but not through natural ground (so a cave under a house isn't part of the house).</li>
 *   <li><b>Portals:</b> gaps up to 3 wide between walls, through walls (or floors) up to 3 thick.</li>
 *   <li><b>Spaces:</b> connected roofed cells, cut at portals, touching a zone. One with at least 8 floored cells
 *       is a room, unless it's a corridor (elongation at least 4, width at most 3, two or more portals). Smaller
 *       spaces (a ladder shaft) and corridors are passages.</li>
 *   <li><b>Edges:</b> each group of connected portals and passages joins every room it touches: kind door if it
 *       has a door, corridor if it has a corridor, otherwise opening. Where a group opens onto space that isn't a
 *       room, the room is joined to {@link NaturalLink}'s node there, or to a new surface node when that spot is
 *       under the sky.</li>
 * </ol>
 * Rooms are reported when their floor spot lies inside the requested area, so neighbouring areas don't report a
 * room twice. Node ids: {@code <world>:<cx>:<cz>:room:<x>,<y>,<z>} from the floor spot.
 */
public final class RoomAnalyzer implements Stepper {
    private static final byte KNOWN = 1, FILLED = 2, WALL = 4, DOOR = 8, BUILT = 16, NATURAL = 32, COUNTS = 64;

    private final WorldView view;
    private final String world;
    private final Box area;
    private final Set<Pos> placed;
    private final Network out;
    private final NaturalLink link;
    private final RoomOptions opt;
    private final BlockTable blocks;

    private final int ox, oy, oz, nx, ny, nz;
    private final int[] ids;
    private final byte[] flags;
    private int phase;
    private int layer;
    private String failure;

    private boolean[] zone;
    private boolean[] roofed;
    private int[] ceiling;
    /** Portal axis per cell: 0 none, 1 z, 2 x, 3 y (the way through). */
    private byte[] portal;

    private final List<Node> rooms = new ArrayList<>();
    private final List<Edge> edges = new ArrayList<>();
    private final List<Pos> unlinked = new ArrayList<>();

    public RoomAnalyzer(WorldView view, String world, Box area, Set<Pos> placed, Network out, NaturalLink link, RoomOptions opt) {
        this.view = view;
        this.world = world;
        this.area = area;
        this.placed = placed;
        this.out = out;
        this.link = link;
        this.opt = opt;
        this.blocks = view.blocks();
        int m = opt.window + opt.dilation + opt.maxGap + 1;
        ox = area.minX - m;
        oz = area.minZ - m;
        oy = Math.max(view.minY(), area.minY - m);
        int top = Math.min(view.maxY(), area.maxY + m + opt.maxCeiling);
        nx = area.sizeX() + 2 * m;
        nz = area.sizeZ() + 2 * m;
        ny = Math.max(0, top - oy + 1);
        ids = new int[nx * ny * nz];
        flags = new byte[nx * ny * nz];
    }

    /** Runs to the end at once (tests, small areas). */
    public RoomAnalyzer analyze() {
        while (true) {
            Status s = step(new Slice() {
                @Override public boolean expired() { return false; }
                @Override public void progress(long done, long total) {}
            });
            if (s != Status.CONTINUE) return this;
        }
    }

    public List<Node> rooms() { return rooms; }
    public List<Edge> edges() { return edges; }
    /** Portal positions that open onto non-room space with no natural node to join. */
    public List<Pos> unlinked() { return unlinked; }

    @Override
    public String failure() {
        return failure;
    }

    /** True while tag, roof and portals are out on a worker. */
    private boolean computing;

    /**
     * Copying runs here, a layer per grain. Tagging, roofs and portals are pure work on the copied arrays, so with
     * worker threads they run off the world thread in one computation (V1.1 §2.9.3); assembling writes the network
     * and stays here.
     */
    @Override
    public Status step(Slice slice) {
        if (computing) {
            slice.result(); // rethrows what the computation threw
            computing = false;
            phase = 4;
        }
        while (!slice.expired()) {
            if (phase == 0) {
                if (layer < ny) {
                    copyLayer(layer++);
                    slice.progress(layer, ny + 5L);
                    continue;
                }
                phase = 1;
            } else if (phase == 1 && slice.workersAvailable()) {
                // The place on a worker is reserved in the step that hands the work over (CD-105).
                if (!slice.workerRoom()) return Status.CONTINUE;
                computing = true;
                return Status.COMPUTE;
            } else if (phase == 1) {
                tag();
                phase = 2;
            } else if (phase == 2) {
                roof();
                phase = 3;
            } else if (phase == 3) {
                portals();
                phase = 4;
            } else if (phase == 4) {
                try {
                    assemble();
                } catch (RuntimeException e) {
                    failure = e.getMessage();
                    return Status.FAILED;
                }
                phase = 5;
                slice.progress(ny + 5L, ny + 5L);
                return Status.DONE;
            } else {
                return Status.DONE;
            }
            slice.progress(ny + phase, ny + 5L);
        }
        return Status.CONTINUE;
    }

    @Override
    public java.util.function.Supplier<Object> computation() {
        if (!computing) return null;
        return () -> {
            tag();
            roof();
            portals();
            return Boolean.TRUE;
        };
    }

    private int idx(int x, int y, int z) {
        return (y * nz + z) * nx + x;
    }

    private boolean in(int x, int y, int z) {
        return x >= 0 && y >= 0 && z >= 0 && x < nx && y < ny && z < nz;
    }

    /** The {@code door} column (V1.1 §1); block keys are never matched. */
    private static boolean isDoor(BlockInfo b) {
        return b.door;
    }

    private static boolean naturalClass(BlockClass c) {
        switch (c) {
            case STONE: case SOIL: case SAND: case ORE: case SNOW: case LEAVES: case WOOD:
                return true;
            default:
                return false;
        }
    }

    private void copyLayer(int y) {
        for (int z = 0; z < nz; z++) {
            for (int x = 0; x < nx; x++) {
                int wx = ox + x, wy = oy + y, wz = oz + z;
                int id = view.block(wx, wy, wz);
                int i = idx(x, y, z);
                ids[i] = id;
                if (id == WorldView.UNKNOWN) continue;
                BlockInfo b = blocks.get(id);
                boolean isPlaced = placed != null && b.blocksMovement && placed.contains(new Pos(wx, wy, wz));
                boolean door = isDoor(b);
                int f = KNOWN;
                if (b.blocksMovement) f |= FILLED;
                if (door) f |= DOOR;
                if (!door && (b.structural || isPlaced)) f |= WALL;
                if (b.cls == BlockClass.BUILT || b.structural || isPlaced) f |= BUILT;
                if (b.blocksMovement && !door && (f & WALL) == 0 && naturalClass(b.cls)) f |= NATURAL;
                if (b.blocksMovement && b.cls != BlockClass.LIGHT) f |= COUNTS;
                flags[i] = (byte) f;
            }
        }
    }

    private boolean has(int i, byte f) {
        return (flags[i] & f) != 0;
    }

    // ---------------------------------------------------------------------------------------------------
    // Constructed cells and zones
    // ---------------------------------------------------------------------------------------------------

    private int[] prefix(boolean[] v) {
        int sx = nx + 1, sz = nz + 1;
        int[] p = new int[sx * (ny + 1) * sz];
        for (int y = 0; y < ny; y++)
            for (int z = 0; z < nz; z++)
                for (int x = 0; x < nx; x++) {
                    int a = v[idx(x, y, z)] ? 1 : 0;
                    int at = ((y + 1) * sz + (z + 1)) * sx + (x + 1);
                    p[at] = a
                        + p[((y) * sz + (z + 1)) * sx + (x + 1)]
                        + p[((y + 1) * sz + (z)) * sx + (x + 1)]
                        + p[((y + 1) * sz + (z + 1)) * sx + (x)]
                        - p[((y) * sz + (z)) * sx + (x + 1)]
                        - p[((y) * sz + (z + 1)) * sx + (x)]
                        - p[((y + 1) * sz + (z)) * sx + (x)]
                        + p[((y) * sz + (z)) * sx + (x)];
                }
        return p;
    }

    /** Sum over the inclusive box, clipped to the copy. */
    private int sum(int[] p, int x0, int y0, int z0, int x1, int y1, int z1) {
        x0 = Math.max(x0, 0); y0 = Math.max(y0, 0); z0 = Math.max(z0, 0);
        x1 = Math.min(x1, nx - 1); y1 = Math.min(y1, ny - 1); z1 = Math.min(z1, nz - 1);
        if (x0 > x1 || y0 > y1 || z0 > z1) return 0;
        int sx = nx + 1, sz = nz + 1;
        int X1 = x1 + 1, Y1 = y1 + 1, Z1 = z1 + 1;
        return p[(Y1 * sz + Z1) * sx + X1]
            - p[(y0 * sz + Z1) * sx + X1]
            - p[(Y1 * sz + z0) * sx + X1]
            - p[(Y1 * sz + Z1) * sx + x0]
            + p[(y0 * sz + z0) * sx + X1]
            + p[(y0 * sz + Z1) * sx + x0]
            + p[(Y1 * sz + z0) * sx + x0]
            - p[(y0 * sz + z0) * sx + x0];
    }

    private void tag() {
        int n = flags.length;
        boolean[] built = new boolean[n];
        boolean[] counts = new boolean[n];
        for (int i = 0; i < n; i++) {
            built[i] = has(i, BUILT) && has(i, COUNTS);
            counts[i] = has(i, COUNTS);
        }
        int[] pb = prefix(built), pf = prefix(counts);
        boolean[] tagged = new boolean[n];
        int w = opt.window;
        for (int y = 0; y < ny; y++)
            for (int z = 0; z < nz; z++)
                for (int x = 0; x < nx; x++) {
                    int b = sum(pb, x - w, y - w, z - w, x + w, y + w, z + w);
                    if (b < opt.minBuilt) continue;
                    int f = sum(pf, x - w, y - w, z - w, x + w, y + w, z + w);
                    if (f > 0 && b * 100 >= opt.constructedPercent * f) tagged[idx(x, y, z)] = true;
                }
        int[] pt = prefix(tagged);
        zone = new boolean[n];
        int d = opt.dilation;
        for (int y = 0; y < ny; y++)
            for (int z = 0; z < nz; z++)
                for (int x = 0; x < nx; x++) {
                    if (sum(pt, x - d, y - d, z - d, x + d, y + d, z + d) > 0) zone[idx(x, y, z)] = true;
                }
    }

    // ---------------------------------------------------------------------------------------------------
    // Roofs and portals
    // ---------------------------------------------------------------------------------------------------

    /** Not a wall and not natural ground: open, contents, or a door. */
    private boolean passable(int i) {
        return has(i, KNOWN) && !has(i, WALL) && !has(i, NATURAL);
    }

    private void roof() {
        int n = flags.length;
        roofed = new boolean[n];
        ceiling = new int[n];
        boolean[] pass = new boolean[n];
        for (int i = 0; i < n; i++) pass[i] = passable(i);
        // A hole in a structural floor (a hatch, at most maxGap wide both ways) roofs what's below it, as the
        // floor would: otherwise a cellar under a hatch would look open to the sky.
        int[] hx = spans(0, pass), hz = spans(2, pass);
        final int far = Integer.MAX_VALUE / 2;
        for (int z = 0; z < nz; z++)
            for (int x = 0; x < nx; x++) {
                int dist = far;
                for (int y = ny - 1; y >= 0; y--) {
                    int i = idx(x, y, z);
                    if (has(i, WALL)) {
                        dist = 0;
                    } else if (!pass[i]) {
                        dist = far;
                    } else {
                        if (dist < far) dist++;
                        ceiling[i] = dist;
                        roofed[i] = dist <= opt.maxCeiling;
                        boolean hole = hx[i] > 0 && hx[i] <= opt.maxGap && hz[i] > 0 && hz[i] <= opt.maxGap;
                        if (hole && roofed[i]) dist = 0;
                    }
                }
            }
    }

    private boolean spaceable(int i) {
        return roofed[i] && passable(i);
    }

    private boolean wallAt(int x, int y, int z) {
        return in(x, y, z) && has(idx(x, y, z), WALL);
    }

    private boolean passableAt(int x, int y, int z) {
        return in(x, y, z) && passable(idx(x, y, z));
    }

    private void portals() {
        int n = flags.length;
        portal = new byte[n];
        // Pass axis z: gaps measured along x. Pass axis x: gaps along z.
        boolean[] candZ = new boolean[n], candX = new boolean[n], candY = new boolean[n];
        boolean[] sp = new boolean[n];
        for (int i = 0; i < n; i++) sp[i] = spaceable(i);
        int[] spanX = spans(0, sp), spanZ = spans(2, sp);
        for (int y = 0; y < ny; y++)
            for (int z = 0; z < nz; z++)
                for (int x = 0; x < nx; x++) {
                    int i = idx(x, y, z);
                    if (!spaceable(i)) continue;
                    boolean gx = spanX[i] > 0 && spanX[i] <= opt.maxGap;
                    boolean gz = spanZ[i] > 0 && spanZ[i] <= opt.maxGap;
                    if (gx && passableAt(x, y, z - 1) && passableAt(x, y, z + 1)) candZ[i] = true;
                    if (gz && passableAt(x - 1, y, z) && passableAt(x + 1, y, z)) candX[i] = true;
                    if (gx && gz && passableAt(x, y - 1, z) && passableAt(x, y + 1, z)) candY[i] = true;
                }
        markThin(candZ, 2, (byte) 1);
        markThin(candX, 0, (byte) 2);
        markThin(candY, 1, (byte) 3);
    }

    /**
     * For each member cell, the length of its run of member cells along an axis (0 x, 2 z) when the run is
     * closed by walls at both ends; 0 when it isn't.
     */
    private int[] spans(int axis, boolean[] member) {
        int[] span = new int[flags.length];
        for (int y = 0; y < ny; y++) {
            int outer = axis == 0 ? nz : nx;
            int inner = axis == 0 ? nx : nz;
            for (int o = 0; o < outer; o++) {
                int a = 0;
                while (a < inner) {
                    int i = axis == 0 ? idx(a, y, o) : idx(o, y, a);
                    if (!member[i]) {
                        a++;
                        continue;
                    }
                    int b = a;
                    while (b + 1 < inner && member[axis == 0 ? idx(b + 1, y, o) : idx(o, y, b + 1)]) b++;
                    boolean closedLow = axis == 0 ? wallAt(a - 1, y, o) : wallAt(o, y, a - 1);
                    boolean closedHigh = axis == 0 ? wallAt(b + 1, y, o) : wallAt(o, y, b + 1);
                    int len = (closedLow && closedHigh) ? b - a + 1 : 0;
                    for (int k = a; k <= b; k++) span[axis == 0 ? idx(k, y, o) : idx(o, y, k)] = len;
                    a = b + 1;
                }
            }
        }
        return span;
    }

    /** Runs of candidates along the pass axis (0 x, 1 y, 2 z) no longer than the wall thickness become portals. */
    private void markThin(boolean[] cand, int axis, byte mark) {
        int la = axis == 0 ? nx : axis == 1 ? ny : nz;
        int lb = axis == 0 ? ny : nx;
        int lc = axis == 2 ? ny : nz;
        for (int b = 0; b < lb; b++)
            for (int c = 0; c < lc; c++) {
                int a = 0;
                while (a < la) {
                    if (!cand[cell(axis, a, b, c)]) {
                        a++;
                        continue;
                    }
                    int e = a;
                    while (e + 1 < la && cand[cell(axis, e + 1, b, c)]) e++;
                    if (e - a + 1 <= opt.maxWallThickness) {
                        for (int k = a; k <= e; k++) {
                            int i = cell(axis, k, b, c);
                            if (portal[i] == 0) portal[i] = mark;
                        }
                    } else {
                        // A long narrow run is a corridor: its mouths, where it opens into wider space, are portals.
                        if (a > 0 && passable(cell(axis, a - 1, b, c)) && portal[cell(axis, a, b, c)] == 0) {
                            portal[cell(axis, a, b, c)] = mark;
                        }
                        if (e + 1 < la && passable(cell(axis, e + 1, b, c)) && portal[cell(axis, e, b, c)] == 0) {
                            portal[cell(axis, e, b, c)] = mark;
                        }
                    }
                    a = e + 1;
                }
            }
    }

    /** Index with coordinate a along the axis, and b, c along the other two. */
    private int cell(int axis, int a, int b, int c) {
        if (axis == 0) return idx(a, b, c);      // a=x, b=y, c=z
        if (axis == 1) return idx(b, a, c);      // a=y, b=x, c=z
        return idx(b, c, a);                     // a=z, b=x, c=y
    }

    // ---------------------------------------------------------------------------------------------------
    // Spaces, portals, rooms and edges
    // ---------------------------------------------------------------------------------------------------

    private static final int[][] N6 = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    /** Labels 6-connected components of cells where {@code member} holds; -1 elsewhere. Returns the count. */
    private int label(boolean[] member, int[] lab) {
        Arrays.fill(lab, -1);
        int count = 0;
        int[] queue = new int[member.length];
        for (int s = 0; s < member.length; s++) {
            if (!member[s] || lab[s] >= 0) continue;
            int head = 0, tail = 0;
            queue[tail++] = s;
            lab[s] = count;
            while (head < tail) {
                int i = queue[head++];
                int x = i % nx, z = (i / nx) % nz, y = i / (nx * nz);
                for (int[] d : N6) {
                    int x2 = x + d[0], y2 = y + d[1], z2 = z + d[2];
                    if (!in(x2, y2, z2)) continue;
                    int j = idx(x2, y2, z2);
                    if (member[j] && lab[j] < 0) {
                        lab[j] = count;
                        queue[tail++] = j;
                    }
                }
            }
            count++;
        }
        return count;
    }

    private Pos world(int i) {
        int x = i % nx, z = (i / nx) % nz, y = i / (nx * nz);
        return new Pos(ox + x, oy + y, oz + z);
    }

    private static final class Space {
        int cells;
        int floored;
        boolean inZone;
        final Box bounds = new Box();
        long sx, sz, sxx, szz, sxz, sy;
        int ceilMin = Integer.MAX_VALUE, ceilMax;
        final List<Integer> flooredCells = new ArrayList<>();
        final TreeMap<String, Integer> furnishings = new TreeMap<>();
        final TreeMap<String, Integer> exposed = new TreeMap<>();
        final TreeSet<Integer> portals = new TreeSet<>();
        int kind; // 0 room, 1 passage (connector), 2 passage (corridor)
        double length, width;
        Node node;
    }

    private static final class Group {
        final List<Integer> portalCells = new ArrayList<>();
        final TreeSet<String> rooms = new TreeSet<>();
        Pos outside;
        boolean door, corridor;
        /** Walls along the group's corridors, for the edge's boundary histogram (V1.1 §2.7). */
        final TreeMap<String, Integer> exposed = new TreeMap<>();
    }

    private void assemble() {
        int n = flags.length;
        boolean[] sp = new boolean[n], pc = new boolean[n];
        for (int i = 0; i < n; i++) {
            if (spaceable(i)) {
                if (portal[i] != 0) pc[i] = true;
                else sp[i] = true;
            }
        }
        int[] sLab = new int[n], pLab = new int[n];
        int sCount = label(sp, sLab);
        int pCount = label(pc, pLab);
        Space[] spaces = new Space[sCount];
        for (int s = 0; s < sCount; s++) spaces[s] = new Space();
        int[] stamp = new int[n];
        Arrays.fill(stamp, -1);
        for (int i = 0; i < n; i++) {
            int s = sLab[i];
            if (s < 0) continue;
            Space S = spaces[s];
            int x = i % nx, z = (i / nx) % nz, y = i / (nx * nz);
            S.cells++;
            if (zone[i]) S.inZone = true;
            S.bounds.add(ox + x, oy + y, oz + z);
            int id = ids[i];
            BlockInfo b = blocks.get(id);
            if (!b.isAir()) S.furnishings.merge(b.key, 1, Integer::sum);
            boolean floored = y > 0 && (has(idx(x, y - 1, z), WALL) || has(idx(x, y - 1, z), NATURAL));
            if (floored && !b.blocksMovement) {
                S.floored++;
                S.flooredCells.add(i);
                long wx = ox + x, wz = oz + z;
                S.sx += wx; S.sz += wz; S.sxx += wx * wx; S.szz += wz * wz; S.sxz += wx * wz; S.sy += oy + y;
                S.ceilMin = Math.min(S.ceilMin, ceiling[i]);
                S.ceilMax = Math.max(S.ceilMax, ceiling[i]);
            }
            for (int[] d : N6) {
                int x2 = x + d[0], y2 = y + d[1], z2 = z + d[2];
                if (!in(x2, y2, z2)) continue;
                int j = idx(x2, y2, z2);
                if (pLab[j] >= 0) S.portals.add(pLab[j]);
                if (has(j, WALL) && stamp[j] != s) {
                    stamp[j] = s;
                    S.exposed.merge(blocks.get(ids[j]).key, 1, Integer::sum);
                }
            }
        }
        // Portal groups: portals, with the passages between them, joined by union-find.
        int[] parent = new int[pCount + sCount];
        for (int k = 0; k < parent.length; k++) parent[k] = k;
        for (int s = 0; s < sCount; s++) {
            Space S = spaces[s];
            if (!S.inZone) continue;
            classify(S);
            if (S.kind != 0) {
                for (int p : S.portals) union(parent, p, pCount + s);
            }
        }
        // Outside cells next to portals; door cells.
        Group[] groups = new Group[pCount + sCount];
        for (int i = 0; i < n; i++) {
            int p = pLab[i];
            if (p < 0) continue;
            int root = find(parent, p);
            Group g = groups[root];
            if (g == null) g = groups[root] = new Group();
            g.portalCells.add(i);
            if (has(i, DOOR)) g.door = true;
            int x = i % nx, z = (i / nx) % nz, y = i / (nx * nz);
            for (int[] d : N6) {
                int x2 = x + d[0], y2 = y + d[1], z2 = z + d[2];
                if (!in(x2, y2, z2)) continue;
                int j = idx(x2, y2, z2);
                if (pLab[j] >= 0 || !passable(j)) continue;
                int s = sLab[j];
                if (s >= 0 && spaces[s].inZone) continue;
                Pos w = world(j);
                if (g.outside == null || w.compareTo(g.outside) < 0) g.outside = w;
            }
        }
        // Rooms.
        List<Space> roomSpaces = new ArrayList<>();
        for (int s = 0; s < sCount; s++) {
            Space S = spaces[s];
            if (!S.inZone || S.kind != 0) continue;
            Node node = roomNode(S);
            if (node == null) continue;
            S.node = node;
            roomSpaces.add(S);
        }
        roomSpaces.sort((a, b) -> a.node.id.compareTo(b.node.id));
        for (Space S : roomSpaces) {
            if (area.contains(S.node.floor.x, S.node.floor.y, S.node.floor.z)) {
                out.add(S.node);
                rooms.add(S.node);
            }
        }
        for (int s = 0; s < sCount; s++) {
            Space S = spaces[s];
            if (!S.inZone) continue;
            for (int p : S.portals) {
                int root = find(parent, p);
                Group g = groups[root];
                if (g == null) continue;
                if (S.kind == 0 && S.node != null) g.rooms.add(S.node.id);
                if (S.kind == 2) {
                    g.corridor = true;
                    for (java.util.Map.Entry<String, Integer> x : S.exposed.entrySet()) g.exposed.merge(x.getKey(), x.getValue(), Integer::sum);
                }
            }
        }
        // Edges, group by group in order of their portal position.
        List<Group> ordered = new ArrayList<>();
        for (Group g : groups) {
            if (g != null) ordered.add(g);
        }
        List<Pos> portalPos = new ArrayList<>();
        for (Group g : ordered) portalPos.add(portalPos(g));
        List<Integer> order = new ArrayList<>();
        for (int k = 0; k < ordered.size(); k++) order.add(k);
        order.sort((a, b) -> portalPos.get(a).compareTo(portalPos.get(b)));
        for (int k : order) edgesFor(ordered.get(k), portalPos.get(k));
    }

    private static int find(int[] parent, int a) {
        while (parent[a] != a) {
            parent[a] = parent[parent[a]];
            a = parent[a];
        }
        return a;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a), rb = find(parent, b);
        if (ra == rb) return;
        if (ra < rb) parent[rb] = ra;
        else parent[ra] = rb;
    }

    /** Room, connector or corridor, from the floored cells' principal axes. */
    private void classify(Space S) {
        if (S.floored > 0) {
            double m = S.floored;
            double vx = S.sxx / m - (S.sx / m) * (S.sx / m);
            double vz = S.szz / m - (S.sz / m) * (S.sz / m);
            double cxz = S.sxz / m - (S.sx / m) * (S.sz / m);
            double tr = vx + vz, det = vx * vz - cxz * cxz;
            double disc = Math.sqrt(Math.max(0, tr * tr / 4 - det));
            double l1 = tr / 2 + disc, l2 = Math.max(0, tr / 2 - disc);
            // A run of n cells has variance (n*n - 1) / 12.
            S.length = Math.sqrt(12 * l1 + 1);
            S.width = Math.sqrt(12 * l2 + 1);
        }
        boolean corridor = S.floored > 0 && S.portals.size() >= 2 && S.width <= opt.corridorWidth + 0.5
            && S.length >= opt.corridorElongation * S.width;
        if (corridor) S.kind = 2;
        else if (S.floored >= opt.minFloored) S.kind = 0;
        else S.kind = 1;
    }

    private Node roomNode(Space S) {
        if (S.flooredCells.isEmpty()) return null;
        double mx = S.sx / (double) S.floored, my = S.sy / (double) S.floored, mz = S.sz / (double) S.floored;
        Pos best = null;
        double bestD = Double.MAX_VALUE;
        for (int i : S.flooredCells) {
            Pos p = world(i);
            double d = (p.x - mx) * (p.x - mx) + (p.y - my) * (p.y - my) + (p.z - mz) * (p.z - mz);
            if (best == null || d < bestD - 1e-9 || (Math.abs(d - bestD) <= 1e-9 && p.compareTo(best) < 0)) {
                best = p;
                bestD = d;
            }
        }
        int size = view.sectionSize();
        String id = world + ":" + Math.floorDiv(best.x, size) + ":" + Math.floorDiv(best.z, size) + ":room:" + best;
        Node node = new Node(id, NodeType.ROOM, best);
        node.floor = best;
        node.bounds.add(S.bounds);
        node.floorArea = S.floored;
        node.ceilingMin = S.ceilMin == Integer.MAX_VALUE ? 0 : S.ceilMin;
        node.ceilingMax = S.ceilMax;
        node.axes[0] = (int) Math.round(S.length);
        node.axes[1] = (int) Math.round(S.width);
        node.axes[2] = S.bounds.sizeY();
        node.exposed.putAll(S.exposed);
        node.furnishings.putAll(S.furnishings);
        return node;
    }

    private Pos portalPos(Group g) {
        double mx = 0, my = 0, mz = 0;
        for (int i : g.portalCells) {
            Pos p = world(i);
            mx += p.x;
            my += p.y;
            mz += p.z;
        }
        int c = g.portalCells.size();
        mx /= c;
        my /= c;
        mz /= c;
        Pos best = null;
        double bestD = Double.MAX_VALUE;
        for (int i : g.portalCells) {
            Pos p = world(i);
            double d = (p.x - mx) * (p.x - mx) + (p.y - my) * (p.y - my) + (p.z - mz) * (p.z - mz);
            if (best == null || d < bestD - 1e-9 || (Math.abs(d - bestD) <= 1e-9 && p.compareTo(best) < 0)) {
                best = p;
                bestD = d;
            }
        }
        return best;
    }

    private int axisAt(Pos p) {
        return portal[idx(p.x - ox, p.y - oy, p.z - oz)];
    }

    private void edgesFor(Group g, Pos pp) {
        EdgeKind kind = g.door ? EdgeKind.DOOR : g.corridor ? EdgeKind.CORRIDOR : EdgeKind.OPENING;
        List<String> rs = new ArrayList<>();
        for (String r : g.rooms) {
            if (out.node(r) != null) rs.add(r);
        }
        int size = view.sectionSize();
        String base = world + ":" + Math.floorDiv(pp.x, size) + ":" + Math.floorDiv(pp.z, size) + ":" + kind.id() + ":" + pp;
        int k = 0;
        for (int a = 0; a < rs.size(); a++) {
            for (int b = a + 1; b < rs.size(); b++) {
                edge(base + (k == 0 ? "" : "/" + k), rs.get(a), rs.get(b), kind, pp, g);
                k++;
            }
        }
        if (g.outside == null || rs.isEmpty()) return;
        String target = link == null ? null : link.nodeAt(g.outside);
        if (target == null && underSky(g.outside)) {
            String sid = world + ":" + Math.floorDiv(g.outside.x, size) + ":" + Math.floorDiv(g.outside.z, size) + ":surface:" + g.outside;
            if (out.node(sid) == null) {
                Node s = new Node(sid, NodeType.SURFACE, g.outside);
                s.floor = g.outside;
                out.add(s);
            }
            target = sid;
        }
        if (target == null || out.node(target) == null) {
            unlinked.add(pp);
            return;
        }
        for (String r : rs) {
            edge(base + (k == 0 ? "" : "/" + k), r, target, kind, pp, g);
            k++;
        }
    }

    private boolean underSky(Pos p) {
        for (int y = p.y + 1; y <= view.maxY(); y++) {
            int id = view.block(p.x, y, p.z);
            if (id == WorldView.UNKNOWN) return false;
            if (blocks.get(id).blocksMovement) return false;
        }
        return true;
    }

    private void edge(String id, String from, String to, EdgeKind kind, Pos pp, Group g) {
        Node a = out.node(from), b = out.node(to);
        Edge e = new Edge(id, from, to, kind);
        if (!g.exposed.isEmpty()) e.setBoundary(g.exposed);
        e.polyline.add(a.pos);
        e.polyline.add(pp);
        e.polyline.add(b.pos);
        e.length = (int) Math.round(Math.sqrt((double) a.pos.dist2(pp)) + Math.sqrt((double) pp.dist2(b.pos)));
        int dy = b.pos.y - a.pos.y;
        e.climb = Math.max(0, dy);
        e.drop = Math.max(0, -dy);
        int axis = axisAt(pp);
        e.steepestStep = axis == 3 ? Math.abs(dy) : Math.min(1, Math.abs(dy));
        Box pb = new Box();
        for (int i : g.portalCells) {
            Pos p = world(i);
            if (p.y == pp.y || axis == 3) pb.add(p.x, p.y, p.z);
        }
        int width = axis == 1 ? pb.sizeX() : axis == 2 ? pb.sizeZ() : Math.min(pb.sizeX(), pb.sizeZ());
        e.widthMin = width;
        e.widthMean = width;
        e.portal = pp;
        if (axis == 1) e.facing = b.pos.z > pp.z ? 180 : 0;
        else if (axis == 2) e.facing = b.pos.x > pp.x ? 90 : 270;
        else e.facing = 0;
        List<Pos> pts = PathFinder.leg(out, e, true);
        e.headingFrom = Math.max(0, PathFinder.leaving(pts));
        e.headingTo = Math.max(0, PathFinder.arrival(pts));
        out.add(e);
        edges.add(e);
    }

    /** For tests: the room nodes, sorted by id. */
    public List<String> roomIds() {
        List<String> ids = new ArrayList<>();
        for (Node r : rooms) ids.add(r.id);
        Collections.sort(ids);
        return ids;
    }
}
