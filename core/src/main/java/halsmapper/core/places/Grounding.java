package halsmapper.core.places;

import halsmapper.core.geom.Pos;
import halsmapper.core.world.Heightmap;

/**
 * Where a route or a search really starts (HM-D050; contract §6a): a {@code from} in the air or inside blocks is
 * moved to where a player could stand. QuestGenerator starts its runs at spawn's height plus an offset, which can be
 * in mid-air or inside a hill.
 *
 * <ul>
 *   <li>Inside blocks with the column's ground known: up to the surface (ground + 1). Not "the nearest floor": in a
 *       hill that is often a cave, and the route would start in a cave the player isn't in.</li>
 *   <li>In the air above the column's ground: down to the surface.</li>
 *   <li>In open space below the ground (a cave, under an overhang): down to the floor below, within
 *       {@link #REACH} blocks; else up to the first floor above within {@link #REACH}.</li>
 *   <li>Anything unknown: unchanged.</li>
 * </ul>
 */
public final class Grounding {
    /** What grounding reads. Heights as {@link Heightmap}: NONE or UNKNOWN when there's no answer. */
    public interface Ground {
        int ground(int x, int z);

        /** 1 = a cell you can't stand in (solid), 0 = open, -1 = unknown. */
        int cell(int x, int y, int z);
    }

    public static final int REACH = 8;

    private Grounding() {
    }

    private static boolean known(int h) {
        return h != Heightmap.NONE && h != Heightmap.UNKNOWN;
    }

    public static Pos ground(Pos p, Ground g) {
        int h = g.ground(p.x, p.z);
        int here = g.cell(p.x, p.y, p.z);
        if (here == 1) {
            if (known(h)) return new Pos(p.x, h + 1, p.z);
            for (int y = p.y + 1; y <= p.y + REACH; y++) {
                if (g.cell(p.x, y, p.z) == 0) return new Pos(p.x, y, p.z);
            }
            return p;
        }
        if (known(h) && p.y > h + 1) return new Pos(p.x, h + 1, p.z);
        if (here != 0) return p;
        // Open, at or below the ground: stand on the floor below.
        if (g.cell(p.x, p.y - 1, p.z) == 1) return p;
        for (int y = p.y - 1; y >= p.y - REACH; y--) {
            int c = g.cell(p.x, y, p.z);
            if (c == 1) return new Pos(p.x, y + 1, p.z);
            if (c < 0) break;
        }
        for (int y = p.y + 1; y <= p.y + REACH; y++) {
            if (g.cell(p.x, y, p.z) == 0 && g.cell(p.x, y - 1, p.z) == 1) return new Pos(p.x, y, p.z);
        }
        return p;
    }
}
