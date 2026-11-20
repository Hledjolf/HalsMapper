package halsmapper.core.network;

import halsmapper.core.json.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The void analyzer's thresholds (design V1.1 §2), from {@code halsmapper/network.json} (mod data, operator
 * tunable). Defaults here equal the shipped file, so a missing key keeps the design's value. Unknown keys are
 * refused, so a typo doesn't silently keep a default.
 *
 * <p>Units: values named {@code ...Units} or {@code cap}/{@code chamberMin} are chamfer units (3 per block);
 * {@code ...Blocks} are blocks; {@code ...Percent} are whole percents.
 */
public final class NetworkParams {
    /** Distance-field cap in chamfer units (12 blocks). */
    public int cap = 36;
    /** Margin of neighbouring cells read around each section, in blocks; equals cap / 3. */
    public int halo = 12;
    /** A maximum is a chamber candidate from this value (units). */
    public int chamberMin = 9;
    /** Overlap merge: d < this% of (ra + rb). */
    public int mergeOverlapPercent = 80;
    /** Shallow saddle: saddle >= lower - max(saddleMinUnits, saddlePercent% of lower). */
    public int saddleMinUnits = 3;
    public int saddlePercent = 25;
    /** Same plateau band: saddle >= this% of the lower maximum. */
    public int plateauBandPercent = 80;
    /** Watershed growth stops below this% of the peak. */
    public int growStopPercent = 50;
    /** Growth along level ground (equal field values) after the last step down, in blocks (V1.1 §2.2 step 4). */
    public int growLevelBlocks = 2;
    public int hallElongation = 2;
    public int tunnelElongation = 4;
    /** A long group is a wide tunnel when the ridge values' spread (standard deviation) is at most this% of their mean. */
    public int tunnelSpreadPercent = 25;
    /** Spurs shorter than their base's value (in blocks) plus this are pruned. */
    public int spurExtraBlocks = 2;
    public int junctionMergeBlocks = 3;
    /** Tunnels shorter than this between a junction and another node merge the two. */
    public int minTunnelBlocks = 4;
    public int minDeadEndBlocks = 3;
    /**
     * A dead end is kept only as the end of a walkable tunnel at least this long outside any chamber's territory
     * (V1.1 §2.4, 2026-11-12: a short spur up a chamber's wall was called "a dead end").
     */
    public int deadEndRunBlocks = 6;
    /**
     * Merge ceiling (V1.1 §2.2, 2026-11-12): a merge is refused when the merged group's span would pass this many
     * mean peak diameters...
     */
    public int mergeSpanDiameters = 3;
    /** ...or this many blocks, whichever is smaller. */
    public int mergeSpanBlocks = 48;
    /** Contact openings (V1.1 §2.4): chambers whose floods meet over at least this many cell faces. */
    public int openingMinCells = 4;
    /** V1.1 §2.4's noise length: a chamber-to-chamber edge shorter than this is an opening, not a tunnel. */
    public int noiseTunnelBlocks = 4;
    /** ...and at least this far (blocks, a cube) from any chamber's territory. */
    public int deadEndChamberClear = 4;
    /** A tunnel that leaves and returns to the same node is kept only from this length. */
    public int minLoopBlocks = 8;
    /** Connected analyzed spaces smaller than this many cells are noise (crevices, overhang gaps). */
    public int minSpaceCells = 64;
    /** The analyzed volume reaches this many blocks above ground (V1.1 §1). */
    public int surfaceBand = 12;
    public int ravineDepth = 8;
    public int ravineWidth = 8;
    /** Player height in blocks; the adapter sets it from the player model. */
    public int playerHeight = 2;
    /** An edge is a swim when at least this% of it is wet. */
    public int wetPercent = 50;
    /** The edge's wet flag is set from this% wet. */
    public int edgeWetFlagPercent = 25;
    public int polylineStep = 4;
    /** Block keys containing any of these words are climb-class (ladders, vines). */
    public final List<String> climbKeys = new ArrayList<>();
    /** Fluid keys containing any of these words are hazards. */
    public final List<String> hazardFluids = new ArrayList<>();

    public NetworkParams() {
        climbKeys.add("Ladder");
        climbKeys.add("Vine");
        hazardFluids.add("Lava");
    }

    /** Defaults overridden by the given JSON text (the shipped {@code network.json} or an operator's copy). */
    public static NetworkParams parse(String jsonText) {
        NetworkParams p = new NetworkParams();
        Map<String, Object> m = Json.parseObject(jsonText);
        for (Map.Entry<String, Object> e : m.entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            if (k.equals("schema")) continue;
            if (k.equals("climbKeys") || k.equals("hazardFluids")) {
                List<Object> a = Json.arr(v);
                if (a == null) throw new Json.ParseException(k + " must be a list");
                List<String> into = k.equals("climbKeys") ? p.climbKeys : p.hazardFluids;
                into.clear();
                for (Object o : a) {
                    if (!(o instanceof String)) throw new Json.ParseException(k + " holds a non-text value");
                    into.add((String) o);
                }
                continue;
            }
            if (!(v instanceof Long)) throw new Json.ParseException(k + " must be a whole number");
            int n = (int) (long) (Long) v;
            if (!p.set(k, n)) throw new Json.ParseException("unknown network setting " + k);
        }
        if (p.cap < 3 || p.cap > 120) throw new Json.ParseException("cap out of range");
        return p;
    }

    private boolean set(String k, int n) {
        switch (k) {
            case "cap": cap = n; return true;
            case "halo": halo = n; return true;
            case "chamberMin": chamberMin = n; return true;
            case "mergeOverlapPercent": mergeOverlapPercent = n; return true;
            case "saddleMinUnits": saddleMinUnits = n; return true;
            case "saddlePercent": saddlePercent = n; return true;
            case "plateauBandPercent": plateauBandPercent = n; return true;
            case "growStopPercent": growStopPercent = n; return true;
            case "growLevelBlocks": growLevelBlocks = n; return true;
            case "hallElongation": hallElongation = n; return true;
            case "tunnelElongation": tunnelElongation = n; return true;
            case "tunnelSpreadPercent": tunnelSpreadPercent = n; return true;
            case "spurExtraBlocks": spurExtraBlocks = n; return true;
            case "junctionMergeBlocks": junctionMergeBlocks = n; return true;
            case "minTunnelBlocks": minTunnelBlocks = n; return true;
            case "minDeadEndBlocks": minDeadEndBlocks = n; return true;
            case "deadEndRunBlocks": deadEndRunBlocks = n; return true;
            case "mergeSpanDiameters": mergeSpanDiameters = n; return true;
            case "mergeSpanBlocks": mergeSpanBlocks = n; return true;
            case "openingMinCells": openingMinCells = n; return true;
            case "noiseTunnelBlocks": noiseTunnelBlocks = n; return true;
            case "deadEndChamberClear": deadEndChamberClear = n; return true;
            case "minLoopBlocks": minLoopBlocks = n; return true;
            case "minSpaceCells": minSpaceCells = n; return true;
            case "surfaceBand": surfaceBand = n; return true;
            case "ravineDepth": ravineDepth = n; return true;
            case "ravineWidth": ravineWidth = n; return true;
            case "playerHeight": playerHeight = n; return true;
            case "wetPercent": wetPercent = n; return true;
            case "edgeWetFlagPercent": edgeWetFlagPercent = n; return true;
            case "polylineStep": polylineStep = n; return true;
            default: return false;
        }
    }

    public boolean isClimbKey(String blockKey) {
        for (String w : climbKeys) {
            if (blockKey.contains(w)) return true;
        }
        return false;
    }

    public boolean isHazardFluid(String fluidKey) {
        for (String w : hazardFluids) {
            if (fluidKey.contains(w)) return true;
        }
        return false;
    }
}
