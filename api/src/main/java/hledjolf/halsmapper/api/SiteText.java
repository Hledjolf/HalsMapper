package hledjolf.halsmapper.api;

import java.util.List;

/** {@code describeSite}'s result (contract §6). */
public record SiteText(Text text, List<Fact> facts) {
    public SiteText {
        facts = List.copyOf(facts);
    }
}
