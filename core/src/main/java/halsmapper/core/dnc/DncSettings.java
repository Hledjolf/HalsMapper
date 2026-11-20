package halsmapper.core.dnc;

import halsmapper.core.blocks.BlockClass;

import java.util.EnumSet;
import java.util.Set;

/** Detect New Construction's settings (V1.0 §6.5, README §7). Operator-tunable; defaults as designed. */
public final class DncSettings {
    public static final int DEFAULT_RADIUS = 2;
    public static final int MAX_RADIUS = 8;

    /** Classes whose changes are natural, not construction (README §7). */
    public final Set<BlockClass> ignore = EnumSet.of(BlockClass.PLANT, BlockClass.LEAVES, BlockClass.CROP,
        BlockClass.FLUID, BlockClass.SNOW, BlockClass.FIRE);
    /** Fluids are compared separately and dropped by default (§6.2). */
    public boolean compareFluids = false;
    /** Operator maximum for the radius, in chunks. */
    public int maxRadius = MAX_RADIUS;
    /** Generator requests in flight at once (§6.1). */
    public int maxInFlight = 2;
    /** A natural cell is "deep" when no open cell is within this many blocks (§6.1 step 2). */
    public int deepReach = 8;
    /** More than this percent of deep natural cells differing means the baseline changed. */
    public int trustPercent = 2;
    /** Fewer deep natural cells than this in a column and the check can't judge, so it trusts. */
    public int trustMinSample = 200;
    /** Job steps a ticket may stay pending before it counts as failed (about 2 minutes at 20 ticks). */
    public int maxPendingSteps = 2400;
    /** Cells per slice check while clustering. */
    public int clusterGrain = 1024;

    /** True when a change from {@code old} to {@code now} is natural and dropped. Air is neutral. */
    public boolean ignored(BlockClass old, BlockClass now) {
        boolean oldOk = old == BlockClass.AIR || ignore.contains(old);
        boolean nowOk = now == BlockClass.AIR || ignore.contains(now);
        return oldOk && nowOk;
    }
}
