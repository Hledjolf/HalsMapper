package halsmapper.core.describe;

import java.util.ArrayList;
import java.util.List;

/** Finished text, plus the facts it mentions (the contract's {@code facts}: kind and key). */
public final class Description {
    public final String text;
    public final List<Fact> facts;

    public Description(String text, List<Fact> facts) {
        this.text = text;
        this.facts = new ArrayList<>(facts);
    }

    @Override
    public String toString() {
        return text;
    }
}
