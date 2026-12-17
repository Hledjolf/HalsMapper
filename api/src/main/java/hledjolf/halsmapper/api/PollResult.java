package hledjolf.halsmapper.api;

import java.util.List;

/**
 * {@code poll}'s answer (contract §1.2). {@code result} is set only with {@code OK}: a {@code List<SiteResult>}, a
 * {@code List<PrefabResult>}, a {@code List<NearestResult>}, a {@code List<PlacementResult>}, a {@link RouteResult}, a {@link SiteText} or a
 * {@link RouteText}, by the call that made the handle; the typed accessors cast for you. {@code reason} (contract
 * §1.4) and {@code field} are set only with {@code FAILED}. {@code progress} is set only while {@code PENDING}, once
 * the work has reported some; otherwise null.
 *
 * <p>With {@code NONE} (0.6, amended 2026-11-18): {@code why} is {@code nothingMatched} (the area was surveyed and
 * nothing fits) or {@code notMappedYet} (less than half the search area surveyed: the player can explore and try
 * again), and {@code surveyed} is the share of the search area surveyed, 0-100, or -1 when the call has no area.
 * Otherwise {@code why} is null and {@code surveyed} -1.
 */
public record PollResult(PollStatus status, Object result, String reason, String field, Progress progress, String why,
                         int surveyed) {
    public static final String NOTHING_MATCHED = "nothingMatched";
    public static final String NOT_MAPPED_YET = "notMappedYet";

    /** As before 0.6's amendment: no {@code why}. */
    public PollResult(PollStatus status, Object result, String reason, String field, Progress progress) {
        this(status, result, reason, field, progress, null, -1);
    }

    /** As before draft 0.4: no progress. */
    public PollResult(PollStatus status, Object result, String reason, String field) {
        this(status, result, reason, field, null);
    }

    public static PollResult pending() {
        return new PollResult(PollStatus.PENDING, null, null, null, null);
    }

    public static PollResult pending(Progress progress) {
        return new PollResult(PollStatus.PENDING, null, null, null, progress);
    }

    @SuppressWarnings("unchecked")
    public List<SiteResult> sites() {
        return (List<SiteResult>) result;
    }

    @SuppressWarnings("unchecked")
    public List<PrefabResult> prefabs() {
        return (List<PrefabResult>) result;
    }

    @SuppressWarnings("unchecked")
    public List<NearestResult> nearest() {
        return (List<NearestResult>) result;
    }

    /** {@code placements} and {@code placementsNear} (contract §5c, from Hal's Mapper 1.1). */
    @SuppressWarnings("unchecked")
    public List<PlacementResult> placements() {
        return (List<PlacementResult>) result;
    }

    public RouteResult route() {
        return (RouteResult) result;
    }

    public SiteText siteText() {
        return (SiteText) result;
    }

    public RouteText routeText() {
        return (RouteText) result;
    }
}
