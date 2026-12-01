package com.epicskydex.asyncengine.core;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.pathfinder.Path;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

public final class CrowdPathCache {

    private static final Logger LOGGER = LogManager.getLogger("AsyncEngine|Crowd");

    private record Entry(BlockPos target, Path path) {}

    // Mob doesn't override equals -> identity semantics, exactly what we want here
    private static final ConcurrentHashMap<Mob, Entry> CACHE = new ConcurrentHashMap<>();

    private static final LongAdder HITS = new LongAdder();
    private static final LongAdder MISSES = new LongAdder();
    private static long lastReportTick = 0;

    static void offer(Mob mob, BlockPos target, Path path) {
        CACHE.put(mob, new Entry(target, path));
    }

    // Called from MixinPathNavigation.recomputePath - works on main thread and on
    // region workers alike, recompute always runs on whichever thread ticks the mob.
    public static Path steal(Mob mob, BlockPos currentTarget) {
        Entry e = CACHE.remove(mob);
        if (e == null) return null;
        if (!e.target().equals(currentTarget)) {
            // goal retargeted between phase A and phase B - the speculation was for the
            // wrong destination, drop it and let vanilla compute fresh
            MISSES.increment();
            return null;
        }
        HITS.increment();
        return e.path();
    }

    // Per-dimension dispatch is strictly sequential on the main thread, so clearing at
    // the end of each dispatch can never eat another dimension's entries.
    public static void endOfTick() {
        if (!CACHE.isEmpty()) CACHE.clear();

        long tick = TelemetrySystem.getCurrentTick();
        if (tick - lastReportTick >= 6000) {
            lastReportTick = tick;
            long h = HITS.sumThenReset();
            long m = MISSES.sumThenReset();
            if (h + m > 0) {
                LOGGER.debug("[AsyncEngine|Crowd] speculative path hit-rate: {}/{} ({}%)",
                    h, h + m, (100 * h) / (h + m));
            }
        }
    }

    public static void clear() { CACHE.clear(); }

    public static int size() { return CACHE.size(); }

    private CrowdPathCache() {}
}
