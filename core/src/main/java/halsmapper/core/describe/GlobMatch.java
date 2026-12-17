package halsmapper.core.describe;

/** Patterns with {@code *} for any text, as the mod data files use them. */
public final class GlobMatch {
    private GlobMatch() {}

    public static boolean fits(String pattern, String s) {
        return Globs.fits(pattern, s);
    }
}
