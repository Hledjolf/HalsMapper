package halsmapper.core.directions;

import halsmapper.core.geom.Pos;
import halsmapper.core.path.Route;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.Heightmap;

/**
 * A route over open ground, for {@code /hm route} when the cave network has no way (1.0.1, HM-D061 item 3: "No way
 * through that I can find" for a walk across open country). It's the overland planner's coarse surface route (V1.2
 * section 1.7), from the player to the target, as a {@link Route} with a polyline and no nodes.
 *
 * <p>Only when both ends are at the surface: within {@link #SURFACE_SLACK} blocks below the ground, or above it. A target
 * down in a cave isn't reached by walking over it, so that stays "no way". Sliced: each grain is one of the planner's,
 * and the surface reads it needs are its own grains.
 */
public final class OverlandRoute implements Stepper {
    /** An end counts as at the surface when it's at most this many blocks below the ground. */
    public static final int SURFACE_SLACK = 6;

    private final SurfaceSource surface;
    private final Pos from;
    private final Pos to;
    private final OverlandPlanner.Params params;
    private int checked;
    private boolean underground;
    private OverlandPlanner.Job job;
    private Route route;

    public OverlandRoute(SurfaceSource surface, Pos from, Pos to) {
        this(surface, from, to, new OverlandPlanner.Params());
    }

    public OverlandRoute(SurfaceSource surface, Pos from, Pos to, OverlandPlanner.Params params) {
        this.surface = surface;
        this.from = from;
        this.to = to;
        this.params = params;
    }

    @Override
    public Status step(Slice slice) {
        while (true) {
            if (checked < 2) {
                Pos p = checked == 0 ? from : to;
                if (!surface.ready(p.x, p.z)) {
                    if (slice.expired()) return Status.CONTINUE;
                    continue;
                }
                if (!atSurface(surface.ground(p.x, p.z), p.y)) {
                    underground = true;
                    return Status.DONE;
                }
                checked++;
                continue;
            }
            if (job == null) job = new OverlandPlanner.Job(surface, from, to, params);
            if (job.step()) {
                OverlandPlanner.Plan plan = job.plan();
                route = plan.found ? toRoute(plan, from, to) : null;
                return Status.DONE;
            }
            if (slice.expired()) return Status.CONTINUE;
        }
    }

    /** The route, once done; null when an end is underground or no way was found over the surface. */
    public Route route() {
        return route;
    }

    /** True when done because an end is below the surface (the cave network's case, not this one's). */
    public boolean underground() {
        return underground;
    }

    /** At most {@link #SURFACE_SLACK} blocks below the ground, or above it. */
    public static boolean atSurface(int ground, int y) {
        if (ground == Heightmap.NONE || ground == Heightmap.UNKNOWN) return false;
        return y >= ground - SURFACE_SLACK;
    }

    /** From, the planner's cells (standing heights), to; lengths flat, as the planner measures them. */
    static Route toRoute(OverlandPlanner.Plan plan, Pos from, Pos to) {
        Route r = new Route();
        add(r, from);
        for (Pos c : plan.cells) add(r, c);
        add(r, to);
        for (int i = 1; i < r.polyline.size(); i++) {
            Pos a = r.polyline.get(i - 1), b = r.polyline.get(i);
            r.length += OverlandPlanner.flat(a, b);
            int dy = b.y - a.y;
            if (dy > 0) r.climb += dy;
            else r.drop -= dy;
        }
        r.cost = r.length;
        return r;
    }

    private static void add(Route r, Pos p) {
        if (r.polyline.isEmpty() || !r.polyline.get(r.polyline.size() - 1).equals(p)) r.polyline.add(p);
    }
}
