package hledjolf.halsmapper.api;

import java.time.Instant;

/** A marker as {@code listByOwner} returns it (contract §3). {@code pos} is the true position the caller gave. */
public record MarkerInfo(String id, String owner, Viewers viewers, Pos pos, String label, String icon, String shape,
                         int radius, Instant expires) {}
