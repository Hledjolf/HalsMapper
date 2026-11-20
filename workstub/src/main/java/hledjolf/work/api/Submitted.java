// Compile-only stub of CommandDeck's commanddeck.work API 1.0, transcribed 2026-11-10 from its spec (specs/work.md)
// to match CommandDeck-1.3.0-dev.jar (CD-110, SHA-256 347f0561...). Never bundled: CommandDeck provides the real classes.
package hledjolf.work.api;

/** The result of a submit: a handle, or a refusal code ({@link #TOO_MANY_JOBS}, ...) with a message for people. */
public record Submitted(JobHandle handle, String refusal, String message) {
    public static final String TOO_MANY_JOBS = "too_many_jobs";
    public static final String UNKNOWN_WORLD = "unknown_world";
    public static final String INVALID = "invalid";

    public boolean ok() {
        return handle != null;
    }

    public static Submitted accepted(JobHandle handle) {
        return new Submitted(handle, null, null);
    }

    public static Submitted refused(String refusal, String message) {
        return new Submitted(null, refusal, message);
    }
}
