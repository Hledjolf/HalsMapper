package hledjolf.halsmapper.api;

import java.util.List;

/**
 * What this install can do (contract §1.1). {@code markersVague}: {@code circle}, {@code offsetPin} or
 * {@code false}. {@code sites}: the {@code findSites} kinds answered now. {@code nearest}: the {@code findNearest}
 * kinds answered now. {@code route}: {@code findRoute} answers. {@code marks}: {@code suggestMark} answers. Empty
 * lists mean notAvailable.
 */
public record Capabilities(String contract, String version, boolean markers, String markersVague, List<String> sites,
                           boolean prefabs, List<String> describeSite, List<String> describeRoute,
                           List<String> nearest, boolean route, boolean marks) {
    public Capabilities {
        sites = List.copyOf(sites);
        describeSite = List.copyOf(describeSite);
        describeRoute = List.copyOf(describeRoute);
        nearest = List.copyOf(nearest);
    }

    /** As before draft 0.4: no {@code findNearest}, {@code findRoute} or {@code suggestMark}. */
    public Capabilities(String contract, String version, boolean markers, String markersVague, List<String> sites,
                        boolean prefabs, List<String> describeSite, List<String> describeRoute) {
        this(contract, version, markers, markersVague, sites, prefabs, describeSite, describeRoute, List.of(), false, false);
    }
}
