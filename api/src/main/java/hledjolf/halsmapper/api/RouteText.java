package hledjolf.halsmapper.api;

import java.util.List;

/** {@code describeRoute}'s result (contract §6). {@code length} in blocks. */
public record RouteText(List<RouteStep> steps, Text summary, int length) {
    public RouteText {
        steps = List.copyOf(steps);
    }
}
