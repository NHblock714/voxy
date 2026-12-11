package me.cortex.voxy.commonImpl;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;

import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

final class RetainedWorlds {
    private static final long QUIET_NANOS = 10_000_000_000L;
    private static final Map<WorldEngine, Entry> retained = new IdentityHashMap<>();

    private RetainedWorlds() {}

    static final class Entry {
        final Path path;
        final WorldEngine world;
        long unusedSince = -1;

        Entry(Path path, WorldEngine world) {
            this.path = path;
            this.world = world;
        }
    }

    static synchronized boolean contains(WorldEngine world) {
        return retained.containsKey(world);
    }

    static synchronized boolean blocksOpen(Supplier<Path> lookupPath) {
        if (retained.isEmpty()) return false;
        var path = lookupPath.get();
        return path == null || retained.values().stream().anyMatch(entry -> entry.path == null
                || path.startsWith(entry.path) || entry.path.startsWith(path));
    }

    static void defer(List<Entry> entries, Runnable finishServices) {
        synchronized (RetainedWorlds.class) {
            for (var entry : entries) retained.put(entry.world, entry);
        }

        // A retained live section can still be dirty. Its saver must outlive it.
        var retirement = new Thread(() -> sweep(entries, finishServices), "Voxy retained world cleaner");
        retirement.setDaemon(true);
        retirement.setPriority(Thread.MIN_PRIORITY);
        retirement.start();
    }

    private static void sweep(List<Entry> entries, Runnable finishServices) {
        while (!entries.isEmpty()) {
            long now = System.nanoTime();
            entries.removeIf(entry -> retireIfIdle(entry, now));
            if (!entries.isEmpty()) {
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException ignored) {
                    // The storage is still owned by these engines.
                }
            }
        }
        finishServices.run();
    }

    private static boolean retireIfIdle(Entry entry, long now) {
        if (!entry.world.isLive()) return true; // A failed close still reserves this path.
        if (entry.world.getWorldRefCount() != 0 || entry.world.getActiveSectionCount() != 0) {
            entry.unusedSince = -1;
            return false;
        }
        if (entry.unusedSince == -1) entry.unusedSince = now;
        if (now - entry.unusedSince < QUIET_NANOS) return false;

        try {
            if (!entry.world.tryFreeIfUnused()) return false;
            synchronized (RetainedWorlds.class) {
                retained.remove(entry.world);
            }
            Logger.info("Released retained Voxy storage: " + entry.path);
        } catch (RuntimeException | LinkageError failure) {
            Logger.error("Could not close retained Voxy storage: " + entry.path, failure);
            return !entry.world.isLive();
        }
        return true;
    }
}
