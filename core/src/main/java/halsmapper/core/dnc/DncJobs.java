package halsmapper.core.dnc;

import java.util.HashMap;
import java.util.Map;

/** One Detect New Construction job per player at a time (V1.0 §6.5). The caller starts and ends them. */
public final class DncJobs {
    private final Map<String, DncJob> running = new HashMap<>();

    /** Registers the job unless its player already has one running; true when registered. */
    public boolean start(DncJob job) {
        if (running.containsKey(job.player())) return false;
        running.put(job.player(), job);
        return true;
    }

    /** The player's running job, or null. */
    public DncJob running(String player) {
        return running.get(player);
    }

    /** Call when the job finished or failed. */
    public void finished(String player) {
        running.remove(player);
    }

    /** Cancels and forgets the player's job (they left, or asked again with "rescan"). */
    public void cancel(String player) {
        DncJob j = running.remove(player);
        if (j != null) j.cancel();
    }
}
