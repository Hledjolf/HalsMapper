package hledjolf.halsmapper.api;

/** A handle's state (contract §1.2). */
public enum PollStatus {
    PENDING("pending"), OK("ok"), NONE("none"), NOT_AVAILABLE("notAvailable"), FAILED("failed");

    private final String id;

    PollStatus(String id) {
        this.id = id;
    }

    /** The contract's spelling. */
    public String id() {
        return id;
    }

    public boolean done() {
        return this != PENDING;
    }
}
