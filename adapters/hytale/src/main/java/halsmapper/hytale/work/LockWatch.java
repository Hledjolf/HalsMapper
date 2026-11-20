package halsmapper.hytale.work;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;

/**
 * Diagnostics for test runs only ({@code -Dhalsmapper.lockWatch=1}): a daemon thread that looks every few
 * milliseconds for a thread blocked on Hal's Mapper's lock and notes where the lock's holder is. A slow-step report
 * adds the last note, so a step that waited for the lock says who held it. Off in normal play.
 */
public final class LockWatch {
    private static volatile String last = "";

    private LockWatch() {}

    /** Starts the watcher when the system property asks for it. */
    public static void startIfAsked(Object lock) {
        if (!"1".equals(System.getProperty("halsmapper.lockWatch"))) return;
        int id = System.identityHashCode(lock);
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(5);
                    for (ThreadInfo ti : mx.dumpAllThreads(true, false, 0)) {
                        if (ti.getThreadState() != Thread.State.BLOCKED || ti.getLockInfo() == null
                            || ti.getLockInfo().getIdentityHashCode() != id) continue;
                        ThreadInfo owner = mx.getThreadInfo(ti.getLockOwnerId(), 12);
                        if (owner == null) continue;
                        StringBuilder b = new StringBuilder("; the lock was held by ").append(owner.getThreadName()).append(" at ");
                        int n = 0;
                        for (StackTraceElement e : owner.getStackTrace()) {
                            if (!e.getClassName().startsWith("halsmapper")) continue;
                            if (n++ > 0) b.append(" < ");
                            b.append(e.getClassName().substring(e.getClassName().lastIndexOf('.') + 1)).append('.')
                                .append(e.getMethodName()).append(':').append(e.getLineNumber());
                            if (n == 5) break;
                        }
                        last = b.toString();
                    }
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    // Diagnostics never take the server down.
                }
            }
        }, "HalsMapper lock watch");
        t.setDaemon(true);
        t.start();
    }

    /** The last holder seen, once; empty when off or nothing was seen. */
    static String lastReport() {
        String s = last;
        last = "";
        return s;
    }
}
