package halsmapper.core.geom;

/**
 * Headings on the horizontal plane. North is -z and east is +x (Hytale's convention; an adapter for a game
 * that differs maps its coordinates before they reach the core). Headings are whole degrees clockwise from
 * north, 0-359.
 */
public final class Compass {
    private Compass() {}

    /** The eight compass points, clockwise from north, as language-file key suffixes ({@code dir.north} ...). */
    public static final String[] POINTS = {"north", "northEast", "east", "southEast", "south", "southWest", "west", "northWest"};

    /** Heading in whole degrees from (dx, dz); 0 when both are 0. */
    public static int heading(int dx, int dz) {
        if (dx == 0 && dz == 0) return 0;
        double deg = Math.toDegrees(Math.atan2(dx, -dz));
        int h = (int) Math.round(deg);
        return ((h % 360) + 360) % 360;
    }

    /** Index into {@link #POINTS} for a heading. */
    public static int point(int heading) {
        return ((heading + 22) / 45) % 8;
    }

    /** Signed smallest turn from heading a to heading b, -179..180 (positive = clockwise = right). */
    public static int turn(int a, int b) {
        int d = ((b - a) % 360 + 360) % 360;
        return d > 180 ? d - 360 : d;
    }
}
