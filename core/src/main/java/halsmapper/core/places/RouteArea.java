package halsmapper.core.places;

import halsmapper.core.markers.WorldPos;
import halsmapper.core.network.Network;
import halsmapper.core.network.NetworkParams;
import halsmapper.core.network.VoidAnalysis;
import halsmapper.core.survey.AreaJob;
import halsmapper.core.survey.Survey;
import halsmapper.core.survey.Surveys;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;
import halsmapper.core.world.ChunkSource;
import halsmapper.core.world.WorldView;

import java.util.function.Supplier;

/**
 * The network a route between two positions is searched in, for {@code describeRoute} and {@code findRoute}
 * alike: the survey's stitched area around both ends (V1.1 §2.9) when the survey is on, else the
 * {@link NetworkSiteSearch.Cache}'s network when it holds the target, else a fresh analysis around both ends.
 * A {@link Stepper}: step it until DONE, then read {@link #network()}. It passes the survey's worker
 * computations through.
 */
final class RouteArea implements Stepper {
    /** Blocks around the box of both ends: room for the cave mouth a route enters by. */
    static final int MARGIN = 32;

    private final ChunkSource world;
    private final WorldPos from;
    private final WorldPos to;
    private final String toSiteId;
    private final NetworkSiteSearch.Cache cache;
    private final NetworkParams params;
    private final Surveys surveys;
    private final int margin;
    private final Survey survey;
    private Network net;
    private AreaJob area;
    private VoidAnalysis analysis;
    private Stepper voids;
    private String failure;

    RouteArea(ChunkSource world, WorldPos from, String toSiteId, WorldPos to, NetworkSiteSearch.Cache cache,
              NetworkParams params, Surveys surveys) {
        this(world, from, toSiteId, to, cache, params, surveys, MARGIN);
    }

    /** {@code margin}: blocks around the box of both ends. */
    RouteArea(ChunkSource world, WorldPos from, String toSiteId, WorldPos to, NetworkSiteSearch.Cache cache,
              NetworkParams params, Surveys surveys, int margin) {
        this.margin = margin;
        this.world = world;
        this.from = from;
        this.to = to;
        this.toSiteId = toSiteId;
        this.cache = cache;
        this.params = params;
        this.surveys = surveys;
        this.survey = surveys == null ? null : surveys.forWorld(from.world);
        if (survey == null) {
            Network cached = cache.get(from.world);
            if (cached != null && (toSiteId == null || cached.node(toSiteId) != null)) net = cached;
        }
    }

    Network network() {
        return net;
    }

    @Override
    public String failure() {
        return failure;
    }

    @Override
    public Supplier<Object> computation() {
        return area == null ? null : area.computation();
    }

    private int lo(int a, int b) {
        return Math.floorDiv(Math.min(a, b) - margin, world.sectionSize());
    }

    private int hi(int a, int b) {
        return Math.floorDiv(Math.max(a, b) + margin, world.sectionSize());
    }

    @Override
    public Status step(Slice slice) {
        if (net != null) return Status.DONE;
        if (survey != null) {
            if (area == null) {
                area = new AreaJob(survey, lo(from.x, to.x), lo(from.z, to.z), hi(from.x, to.x), hi(from.z, to.z), surveys.noWorkers());
            }
            Status s = area.step(slice);
            if (s == Status.FAILED) {
                failure = area.failure();
                return s;
            }
            if (s != Status.DONE) return s;
            net = area.network();
            cache.put(from.world, net);
            return Status.DONE;
        }
        if (analysis == null) {
            analysis = new VoidAnalysis(new WorldView(world), from.world, params);
            analysis.add(lo(from.x, to.x), lo(from.z, to.z), hi(from.x, to.x), hi(from.z, to.z), world.minSection(), world.maxSection());
            voids = analysis.job();
        }
        if (voids.step(slice) != Status.DONE) return Status.CONTINUE;
        net = analysis.network();
        cache.put(from.world, net);
        return Status.DONE;
    }
}
