package halsmapper.core.markers;

/**
 * Port: the time, in milliseconds. Marker expiry and handle lifetimes (contract §1.2, §3) read it. The adapter
 * gives epoch milliseconds, so a marker's expiry instant survives a restart; tests give a counter they move.
 */
public interface Clock {
    long nowMillis();
}
