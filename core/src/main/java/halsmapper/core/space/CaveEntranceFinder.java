package halsmapper.core.space;

import halsmapper.core.geom.Pos;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.Heightmap;
import halsmapper.core.world.WorldView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The 1.0 cave-entrance detector (V1.0 §7.1), as a job with one-chunk grain.
 *
 * <p>A <b>mouth</b> is an open cell C under cover (terrain above it in its column, by the heightmap's
 * {@code ground}, so forest canopy and roofs don't count) with a horizontal neighbour F that is outside (no terrain
 * above) and floored, where the opening at C is at least 3 tall and 2 wide. From C the flood fill, kept to covered
 * cells, must reach at least {@link #MIN_COVERED} cells. Each covered space found that way is one entrance; its
 * position is the outside floor cell F of the space's mouth that comes first in position order, so the answer and
 * its site id don't depend on where the search started.
 *
 * <p>Chunks are searched nearest first (by horizontal distance from {@code near} to the chunk), and the job stops
 * once it has {@code limit} entrances no farther than the next chunk could hold. Unloaded chunks are skipped.
 */
public final class CaveEntranceFinder implements Stepper {
    public static final int MIN_COVERED = 12;
    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    /** Accepts or rejects a found entrance by what its covered space holds (the query's filters). */
    public interface Check {
        boolean accept(SpaceFacts facts);
    }

    public static final class Entrance {
        public final Pos pos;
        /** The first covered cell inside. */
        public final Pos inside;
        public final int distance;
        public final boolean provisional;
        public final int coveredCells;
        public final SpaceFacts facts;

        Entrance(Pos pos, Pos inside, int distance, boolean provisional, int coveredCells, SpaceFacts facts) {
            this.pos = pos;
            this.inside = inside;
            this.distance = distance;
            this.provisional = provisional;
            this.coveredCells = coveredCells;
            this.facts = facts;
        }

        /** The site id: {@code <world>:<cx>:<cz>:entrance:<x>,<y>,<z>} (contract §4). */
        public String siteId(String world, int sectionSize) {
            return world + ":" + Math.floorDiv(pos.x, sectionSize) + ":" + Math.floorDiv(pos.z, sectionSize) + ":entrance:"
                + pos.x + "," + pos.y + "," + pos.z;
        }
    }

    private final Heights heights;
    private final WorldView view;
    private final Pos near;
    private final int radius;
    private final int limit;
    private final boolean provisionalOk;
    private final Check check;
    private final List<int[]> chunks = new ArrayList<>();
    private int nextChunk;
    private final Set<Long> claimed = new HashSet<>();
    private final List<Entrance> found = new ArrayList<>();
    private boolean finished;

    public CaveEntranceFinder(WorldView view, Pos near, int radius, int limit, boolean provisionalOk, Check check) {
        this.view = view;
        this.heights = new Heights(view);
        this.near = near;
        this.radius = radius;
        this.limit = limit;
        this.provisionalOk = provisionalOk;
        this.check = check;
        int size = view.sectionSize();
        int c0x = Math.floorDiv(near.x - radius, size), c1x = Math.floorDiv(near.x + radius, size);
        int c0z = Math.floorDiv(near.z - radius, size), c1z = Math.floorDiv(near.z + radius, size);
        for (int cz = c0z; cz <= c1z; cz++) {
            for (int cx = c0x; cx <= c1x; cx++) {
                int d = chunkDistance(cx, cz);
                if (d <= radius) chunks.add(new int[] {cx, cz, d});
            }
        }
        chunks.sort((a, b) -> a[2] != b[2] ? Integer.compare(a[2], b[2]) : a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
    }

    /** Horizontal distance from near to the nearest point of the chunk's column, rounded down. */
    private int chunkDistance(int cx, int cz) {
        int size = view.sectionSize();
        int x0 = cx * size, z0 = cz * size;
        int dx = near.x < x0 ? x0 - near.x : near.x > x0 + size - 1 ? near.x - (x0 + size - 1) : 0;
        int dz = near.z < z0 ? z0 - near.z : near.z > z0 + size - 1 ? near.z - (z0 + size - 1) : 0;
        return (int) Math.sqrt((double) dx * dx + (double) dz * dz);
    }

    @Override
    public Status step(Slice slice) {
        while (!finished && !slice.expired()) {
            if (nextChunk >= chunks.size() || enough()) {
                finished = true;
                break;
            }
            int[] c = chunks.get(nextChunk++);
            if (view.source().isLoaded(c[0], c[1])) searchChunk(c[0], c[1]);
            slice.progress(nextChunk, chunks.size());
        }
        if (finished) {
            sortFound();
            while (found.size() > limit) found.remove(found.size() - 1);
            return Status.DONE;
        }
        return Status.CONTINUE;
    }

    private boolean enough() {
        if (found.size() < limit) return false;
        sortFound();
        int kth = found.get(limit - 1).distance;
        return chunks.get(nextChunk)[2] > kth;
    }

    private void sortFound() {
        found.sort((a, b) -> a.distance != b.distance ? Integer.compare(a.distance, b.distance) : a.pos.compareTo(b.pos));
    }

    /** Results so far, nearest first (all of them once DONE, cut to the limit). */
    public List<Entrance> results() {
        return found;
    }

    private void searchChunk(int cx, int cz) {
        int size = view.sectionSize();
        Heightmap h = heights.at(cx * size, cz * size);
        for (int lz = 0; lz < size; lz++) {
            for (int lx = 0; lx < size; lx++) {
                int g = h.ground(lx, lz);
                if (g == Heightmap.NONE || g == Heightmap.UNKNOWN) continue;
                int x = cx * size + lx, z = cz * size + lz, y = g + 1;
                // F = (x, y, z): the outside floor cell, sitting on its column's ground.
                if (!view.isOpen(x, y, z)) continue;
                for (int[] s : SIDES) {
                    int ix = x + s[0], iz = z + s[1];
                    if (claimed.contains(FloodFill.key(ix, y, iz))) continue;
                    if (!isMouth(ix, y, iz, s)) continue;
                    tryEntrance(new Pos(ix, y, iz));
                }
            }
        }
    }

    /** C = (x, y, z) is covered, open 3 tall, and 2 wide (a side cell perpendicular to the way in is open 3 tall too). */
    private boolean isMouth(int x, int y, int z, int[] in) {
        if (!heights.covered(x, y, z) || !open3(x, y, z)) return false;
        int px = in[1], pz = in[0];
        return open3(x + px, y, z + pz) || open3(x - px, y, z - pz);
    }

    private boolean open3(int x, int y, int z) {
        return view.isOpen(x, y, z) && view.isOpen(x, y + 1, z) && view.isOpen(x, y + 2, z);
    }

    private void tryEntrance(Pos inside) {
        FloodFill.Options o = new FloodFill.Options().filter((x, y, z) -> heights.covered(x, y, z));
        FloodFill.Result fill = FloodFill.fill(heights, inside, o);
        for (Pos p : fill.cells) claimed.add(FloodFill.key(p.x, p.y, p.z));
        if (fill.size() < MIN_COVERED) return;
        boolean provisional = fill.unknownTouched > 0;
        if (provisional && !provisionalOk) return;

        // The space's own mouth, first in position order: independent of where the search began.
        Pos bestF = null, bestC = null;
        for (Pos c : fill.cells) {
            for (int[] s : SIDES) {
                int fx = c.x - s[0], fz = c.z - s[1];
                if (!view.isOpen(fx, c.y, fz) || !heights.outside(fx, c.y, fz) || !view.isFilled(fx, c.y - 1, fz)) continue;
                if (!isMouth(c.x, c.y, c.z, s)) continue;
                Pos f = new Pos(fx, c.y, fz);
                if (bestF == null || f.compareTo(bestF) < 0) {
                    bestF = f;
                    bestC = c;
                }
            }
        }
        if (bestF == null) return;
        int dist = bestF.distance(near);
        if (dist > radius) return;
        SpaceFacts facts = SpaceFacts.of(view, fill);
        if (check != null && !check.accept(facts)) return;
        found.add(new Entrance(bestF, bestC, dist, provisional, fill.size(), facts));
    }
}
