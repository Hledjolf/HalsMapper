package hledjolf.halsmapper.api;

/** A call that answers later; pass it to {@link Places#poll} (contract §1.2). */
public record Handle(String id) {}
