package hledjolf.halsmapper.api;

import java.util.List;

/**
 * What this install can do (contract §1.1). {@code markersVague}: {@code circle}, {@code offsetPin} or
 * {@code false}. {@code sites}: the {@code findSites} kinds answered now. {@code nearest}: the {@code findNearest}
 * kinds answered now. {@code route}: {@code findRoute} answers. {@code marks}: {@code suggestMark} answers. Empty
 * lists mean notAvailable. From 1.1: {@code routeTrail} ({@code route.trail}): {@code findRoute}'s answers carry
 * {@link RouteResult#trail()}; {@code huntStarter}: the {@link Places#registerHuntStarter} slot exists. Both false
 * from a 1.0 install. From Hal's Mapper 1.0.2: {@code spawners}, {@code "live"} when {@code findNearest} with
 * {@code kind: spawner} reads the world's spawn markers itself; null before. From Hal's Mapper 1.1: {@code placements},
 * {@link Places#placements} and {@link Places#placementsNear} answer (contract §5c, proposed for 1.2); false before.
 */
public record Capabilities(String contract, String version, boolean markers, String markersVague, List<String> sites,
                           boolean prefabs, List<String> describeSite, List<String> describeRoute,
                           List<String> nearest, boolean route, boolean marks, boolean routeTrail, boolean huntStarter,
                           String spawners, boolean placements) {
    public Capabilities {
        sites = List.copyOf(sites);
        describeSite = List.copyOf(describeSite);
        describeRoute = List.copyOf(describeRoute);
        nearest = List.copyOf(nearest);
    }

    /** The same as {@link #routeTrail()}, under the name QuestGenerator 1.0.1 looks for (QG-D102). */
    public boolean trail() {
        return routeTrail;
    }

    /** As in Hal's Mapper 1.0.2: no {@code placements}. */
    public Capabilities(String contract, String version, boolean markers, String markersVague, List<String> sites,
                        boolean prefabs, List<String> describeSite, List<String> describeRoute,
                        List<String> nearest, boolean route, boolean marks, boolean routeTrail, boolean huntStarter,
                        String spawners) {
        this(contract, version, markers, markersVague, sites, prefabs, describeSite, describeRoute, nearest, route, marks, routeTrail, huntStarter, spawners, false);
    }

    /** As in 1.1: no {@code spawners}. */
    public Capabilities(String contract, String version, boolean markers, String markersVague, List<String> sites,
                        boolean prefabs, List<String> describeSite, List<String> describeRoute,
                        List<String> nearest, boolean route, boolean marks, boolean routeTrail, boolean huntStarter) {
        this(contract, version, markers, markersVague, sites, prefabs, describeSite, describeRoute, nearest, route, marks, routeTrail, huntStarter, null);
    }

    /** As in 1.0: no {@code route.trail}, no {@code huntStarter}. */
    public Capabilities(String contract, String version, boolean markers, String markersVague, List<String> sites,
                        boolean prefabs, List<String> describeSite, List<String> describeRoute,
                        List<String> nearest, boolean route, boolean marks) {
        this(contract, version, markers, markersVague, sites, prefabs, describeSite, describeRoute, nearest, route, marks, false, false);
    }

    /** As before draft 0.4: no {@code findNearest}, {@code findRoute} or {@code suggestMark}. */
    public Capabilities(String contract, String version, boolean markers, String markersVague, List<String> sites,
                        boolean prefabs, List<String> describeSite, List<String> describeRoute) {
        this(contract, version, markers, markersVague, sites, prefabs, describeSite, describeRoute, List.of(), false, false);
    }
}
