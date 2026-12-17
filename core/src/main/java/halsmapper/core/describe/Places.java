package halsmapper.core.describe;

import halsmapper.core.geom.Pos;

/** Port: the landmark a viewer is in or beside, for a description to lead with its name (V1.1 §2.9.7a). */
public interface Places {
    /** {id, words}: the landmark and the name this player knows it by, or null. */
    String[] at(String world, Pos viewer, String player);
}
