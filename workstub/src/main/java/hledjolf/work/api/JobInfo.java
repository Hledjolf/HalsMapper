// Compile-only stub of CommandDeck's commanddeck.work API 1.0, transcribed 2026-11-10 from its spec (specs/work.md)
// to match CommandDeck-1.3.0-dev.jar (CD-110, SHA-256 347f0561...). Never bundled: CommandDeck provides the real classes.
package hledjolf.work.api;

/**
 * A job as {@code /deck work} shows it.
 *
 * @param world the world it runs with (the default world's name for a job bound to none)
 * @param progressTotal -1 when unknown
 * @param microsRecent the time used over the last 100 ticks of its world
 * @param longestStepMicros its longest single step
 * @param overruns how many of its steps overran their slice by 200 µs or more
 * @param microsWorker its time on worker threads, which costs no tick budget
 * @param debtMicros overrun still to repay; the job sits out ticks until it's 0
 */
public record JobInfo(String id, String owner, String name, Priority priority, String world, String player,
                      JobState state, long progressDone, long progressTotal, long microsUsed, long microsRecent,
                      long longestStepMicros, long overruns, long microsWorker, long debtMicros) {}
