package halsmapper.core.places;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A poll's answer (contract §1.2): a status, and the result (JSON values, in the contract's shapes) with OK, or a
 * reason code (§1.4) and the field with FAILED. The adapter turns it into the API's {@code PollResult}.
 */
public final class Answer {
    public static final String PENDING = "pending";
    public static final String OK = "ok";
    public static final String NONE = "none";
    public static final String NOT_AVAILABLE = "notAvailable";
    public static final String FAILED = "failed";

    public final String status;
    public final Object result;
    public final String reason;
    public final String field;
    /** While pending: the job's progress in its own units (contract §1.2); -1 when it hasn't reported any. */
    public final long progressDone;
    /** -1 when unknown. */
    public final long progressTotal;
    /** With NONE (contract 0.6, amended, HM-D045): {@link #NOTHING_MATCHED} or {@link #NOT_MAPPED_YET}. */
    public final String why;
    /** With NONE: the share of the search area surveyed, 0-100; -1 when unknown. */
    public final int surveyed;

    public static final String NOTHING_MATCHED = "nothingMatched";
    public static final String NOT_MAPPED_YET = "notMappedYet";

    private Answer(String status, Object result, String reason, String field) {
        this(status, result, reason, field, -1, -1);
    }

    private Answer(String status, Object result, String reason, String field, long done, long total) {
        this(status, result, reason, field, done, total, null, -1);
    }

    private Answer(String status, Object result, String reason, String field, long done, long total, String why, int surveyed) {
        this.why = why;
        this.surveyed = surveyed;
        this.status = status;
        this.result = result;
        this.reason = reason;
        this.field = field;
        this.progressDone = done;
        this.progressTotal = total;
    }

    public static Answer pending() {
        return new Answer(PENDING, null, null, null);
    }

    /** Pending, with the progress reported so far (contract §1.2: {@code progress: {done, total}}). */
    public static Answer pending(long done, long total) {
        return new Answer(PENDING, null, null, null, done, total);
    }

    public static Answer ok(Object result) {
        return new Answer(OK, result, null, null);
    }

    public static Answer none() {
        return none(NOTHING_MATCHED, -1);
    }

    /**
     * Nothing matched, and why: {@code surveyed} under 50 makes it {@link #NOT_MAPPED_YET} whatever {@code why} says
     * (contract §1.2: less than half the search area surveyed).
     */
    public static Answer none(String why, int surveyed) {
        String w = surveyed >= 0 && surveyed < 50 ? NOT_MAPPED_YET : why == null ? NOTHING_MATCHED : why;
        return new Answer(NONE, null, null, null, -1, -1, w, surveyed);
    }

    public static Answer notAvailable() {
        return new Answer(NOT_AVAILABLE, null, null, null);
    }

    public static Answer failed(String reason, String field) {
        return new Answer(FAILED, null, reason, field);
    }

    public boolean done() {
        return !PENDING.equals(status);
    }

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status);
        if (result != null) m.put("result", result);
        if (reason != null) m.put("reason", reason);
        if (field != null) m.put("field", field);
        if (why != null) m.put("why", why);
        if (surveyed >= 0) m.put("surveyed", (long) surveyed);
        if (PENDING.equals(status) && progressDone >= 0) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("done", progressDone);
            p.put("total", progressTotal);
            m.put("progress", p);
        }
        return m;
    }

    @Override
    public String toString() {
        return toJson().toString();
    }
}
