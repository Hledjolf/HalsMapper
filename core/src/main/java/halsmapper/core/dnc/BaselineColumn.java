package halsmapper.core.dnc;

import halsmapper.core.world.SectionData;

import java.util.HashMap;
import java.util.Map;

/**
 * A chunk column as it was first made: from the world's generator (V1.0 §6.1 step 1) or from a WorldBackup
 * snapshot (step 3). Sections use the same runtime block and fluid ids as the live world (the adapter maps
 * them). A section the column doesn't hold reads as all air (generators leave the sky empty).
 */
public final class BaselineColumn {
    public enum Status { PENDING, READY, FAILED }

    /** Where the baseline came from. */
    public enum From { GENERATOR, FALLBACK }

    public final int cx;
    public final int cz;
    public final Status status;
    /** Why it failed (FAILED only); a short code such as {@code timeout} or {@code generatorError}. */
    public final String reason;
    private final Map<Integer, SectionData> sections = new HashMap<>();

    private BaselineColumn(int cx, int cz, Status status, String reason) {
        this.cx = cx;
        this.cz = cz;
        this.status = status;
        this.reason = reason;
    }

    public static BaselineColumn pending(int cx, int cz) {
        return new BaselineColumn(cx, cz, Status.PENDING, null);
    }

    public static BaselineColumn failed(int cx, int cz, String reason) {
        return new BaselineColumn(cx, cz, Status.FAILED, reason);
    }

    /** A ready column; add its sections with {@link #put}. */
    public static BaselineColumn ready(int cx, int cz) {
        return new BaselineColumn(cx, cz, Status.READY, null);
    }

    public BaselineColumn put(SectionData s) {
        sections.put(s.sy, s);
        return this;
    }

    /** The section at section y, or null (all air). */
    public SectionData section(int sy) {
        return sections.get(sy);
    }
}
