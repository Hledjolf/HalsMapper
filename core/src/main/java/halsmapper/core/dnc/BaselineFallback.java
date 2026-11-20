package halsmapper.core.dnc;

/**
 * Port (optional): WorldBackup's copy of a chunk column from a snapshot older than the chunk's first player
 * edit (V1.0 §6.1 step 3). Snapshot reads are file reads, so they go by ticket and poll like the generator: the
 * adapter reads off the game thread, the core only polls. Absent when WorldBackup isn't installed; until
 * WorldBackup's read API is agreed, {@link #NONE} ("can't tell").
 */
public interface BaselineFallback {
    /** Asks for a chunk's snapshot copy: a ticket, or -1 when no suitable snapshot holds this chunk. */
    int request(int cx, int cz);

    /** PENDING while reading, then READY with the column or FAILED. */
    BaselineColumn poll(int ticket);

    /** Done with a ticket (its data may be dropped). */
    void release(int ticket);

    /** No snapshots: every request answers -1. */
    BaselineFallback NONE = new BaselineFallback() {
        @Override
        public int request(int cx, int cz) {
            return -1;
        }

        @Override
        public BaselineColumn poll(int ticket) {
            return BaselineColumn.failed(0, 0, "no snapshot");
        }

        @Override
        public void release(int ticket) {}
    };
}
