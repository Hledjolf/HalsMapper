package halsmapper.core.network;

import halsmapper.core.world.WorldView;

/** One-shot entry point: the network for a chunk range and section band (V1.1 §2). */
public final class VoidAnalyzer {
    private VoidAnalyzer() {}

    public static Network analyze(WorldView view, String world, int cx0, int cz0, int cx1, int cz1, int sy0, int sy1, NetworkParams params) {
        VoidAnalysis a = new VoidAnalysis(view, world, params);
        a.add(cx0, cz0, cx1, cz1, sy0, sy1);
        return a.network();
    }
}
