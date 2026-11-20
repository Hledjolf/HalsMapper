package hledjolf.halsmapper.api;

/** {@code addMarker}'s answer: ok with an id, or a reason code (contract §1.4) and the field it concerns. */
public record MarkerResult(boolean ok, String id, String reason, String field) {
    public static MarkerResult ok(String id) {
        return new MarkerResult(true, id, null, null);
    }

    public static MarkerResult refused(String reason, String field) {
        return new MarkerResult(false, null, reason, field);
    }
}
