package hledjolf.halsmapper.api;

/**
 * A site from {@code findSites} (contract §4): its id and its floor position. Keep both; Hal's Mapper re-finds the
 * site from {@code pos} when the id has gone stale. {@code id} may be null to describe the open space at a position.
 */
public record SiteRef(String id, Pos pos) {
    public static SiteRef at(Pos pos) {
        return new SiteRef(null, pos);
    }
}
