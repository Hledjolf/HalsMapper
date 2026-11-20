package halsmapper.core.markers;

/**
 * Owner strings (contract §1.3): {@code <kind>:<mod id>:<rest>}, e.g. {@code quest:Hledjolf:QuestGenerator:egg_hunt:17}.
 *
 * <p>A mod id may itself hold a colon (Hytale's {@code Group:Name}), so segments are never counted. The rule: the
 * kind is the text before the first colon (non-empty); an owner is <b>under</b> a mod id when the text after the
 * kind's colon equals the mod id, or starts with the mod id followed by a colon. That works for bare ids
 * ({@code examplemod}) and {@code Group:Name} alike, and {@code Hledjolf:Quest} never matches an owner of
 * {@code Hledjolf:QuestGenerator}.
 *
 * <p>Prefixes match whole segments: a prefix ending in a colon matches every owner that starts with it; any other
 * prefix matches the owner equal to it or any owner that continues it with a colon.
 */
public final class Owners {
    private Owners() {}

    /** The kind (text before the first colon), or null when there is no non-empty kind. */
    public static String kind(String owner) {
        if (owner == null) return null;
        int c = owner.indexOf(':');
        if (c <= 0) return null;
        return owner.substring(0, c);
    }

    /** True when {@code owner} is under {@code modId}, by the rule above. */
    public static boolean isUnder(String owner, String modId) {
        if (owner == null || modId == null || modId.isEmpty()) return false;
        String k = kind(owner);
        if (k == null) return false;
        String rest = owner.substring(k.length() + 1);
        if (rest.equals(modId)) return true;
        return rest.startsWith(modId) && rest.length() > modId.length() && rest.charAt(modId.length()) == ':';
    }

    /** A prefix is under a mod id when, without its trailing colon, it's an owner under the mod id. */
    public static boolean prefixUnder(String prefix, String modId) {
        if (prefix == null) return false;
        String p = prefix.endsWith(":") ? prefix.substring(0, prefix.length() - 1) : prefix;
        return isUnder(p, modId);
    }

    /** Whole-segment prefix match. */
    public static boolean covers(String owner, String prefix) {
        if (owner == null || prefix == null || prefix.isEmpty()) return false;
        if (prefix.endsWith(":")) return owner.startsWith(prefix);
        return owner.equals(prefix) || (owner.startsWith(prefix) && owner.charAt(prefix.length()) == ':');
    }
}
