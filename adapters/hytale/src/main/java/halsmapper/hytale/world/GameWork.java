package halsmapper.hytale.world;

import com.hypixel.hytale.builtin.worldgen.chunk.ChunkGenerator;
import com.hypixel.hytale.server.core.HytaleServer;
import com.hypixel.hytale.server.core.work.WorkBand;
import com.hypixel.hytale.server.core.work.WorkItem;
import com.hypixel.hytale.server.core.work.WorkScope;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;

/**
 * The game's own threads, as Hytale 0.8.1 offers them. Its generator no longer runs work for a caller
 * ({@code execute(seed, ...)} is gone) and {@code IWorldGen.generate} hands back a {@link WorkItem}: both go to the game's
 * work pool, under one scope of ours, at low priority so the world's own chunks come first. The shared
 * {@code SCHEDULED_EXECUTOR} is gone too: {@link #scheduler()} is the server's task scheduler.
 */
public final class GameWork {
    private static volatile WorkScope scope;

    private GameWork() {}

    private static WorkScope scope() {
        WorkScope s = scope;
        if (s == null) {
            synchronized (GameWork.class) {
                if (scope == null) scope = HytaleServer.get().getWorkPool().getDefaultBucket().newScope("halsmapper");
                s = scope;
            }
        }
        return s;
    }

    /** Runs {@code item} on the game's work pool. */
    public static <T> CompletableFuture<T> submit(WorkItem<T> item) {
        item.setPriority(WorkBand.LOW, 1f);
        return scope().submit(item);
    }

    /** Runs {@code body} with {@code g} bound to the thread, as the generator's own work runs. */
    public static <T> CompletableFuture<T> bound(ChunkGenerator g, Supplier<T> body) {
        return submit(new WorkItem<T>() {
            @Override
            protected T run() {
                return g.callBound(body);
            }
        });
    }

    /** The server's scheduler, for timers and short work off the world's thread. */
    public static ScheduledExecutorService scheduler() {
        return HytaleServer.get().getTaskScheduler();
    }
}
