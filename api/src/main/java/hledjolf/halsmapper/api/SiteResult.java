package hledjolf.halsmapper.api;

/** One {@code findSites} result (contract §4). {@code site.pos()} equals {@code pos}. */
public record SiteResult(Pos pos, String kind, SiteRef site, int depth, int distance, boolean provisional) {}
