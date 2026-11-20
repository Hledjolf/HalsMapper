package halsmapper.core.survey;

/** Port: each world's survey, for searches, routes and hunts to build on (V1.1 §2.9). */
public interface Surveys {
    /** The world's survey, or null when it has none (searches then analyze on the spot, as before). */
    Survey forWorld(String world);

    /**
     * The largest radius (blocks) one stitched area covers: a search asking for more looks at this much around its
     * centre. A stitched area's working memory grows with its size.
     */
    default int maxRadius() {
        return 512;
    }

    /** Told once when the runner has no worker threads; may be null. */
    default SurveyJob.NoWorkers noWorkers() {
        return null;
    }
}
