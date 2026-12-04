package halsmapper.core.places;

import halsmapper.core.work.Stepper;

/**
 * The work behind one handle: a {@link Stepper} that, once DONE, holds its result as JSON values in the
 * contract's shape. An empty list (or null) means nothing matched: the handle answers {@code none}.
 */
public interface PlaceJob extends Stepper {
    Object result();

    /**
     * Why the answer is what it is, in a line for the server log: for a search, how many candidates each rule left
     * out (HM-D045). Null when there's nothing to say.
     */
    default String why() {
        return null;
    }

    /** With an answer: a line for the server log saying what it was (a description's words), or null for none. */
    default String said() {
        return null;
    }

    /** With an empty answer: the share of the search area surveyed (0-100), or -1 when unknown (HM-D045). */
    default int surveyed() {
        return -1;
    }
}
