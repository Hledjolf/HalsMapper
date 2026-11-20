package hledjolf.halsmapper.api;

/** Something a description mentions: {@code kind} (block, fluid, shape ...) and its key (contract §6). */
public record Fact(String kind, String key) {}
