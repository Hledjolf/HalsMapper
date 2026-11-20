package hledjolf.halsmapper.api;

/** A pending handle's progress (contract §1.2), in Hal's Mapper's own units. {@code total} is -1 when unknown. */
public record Progress(long done, long total) {}
