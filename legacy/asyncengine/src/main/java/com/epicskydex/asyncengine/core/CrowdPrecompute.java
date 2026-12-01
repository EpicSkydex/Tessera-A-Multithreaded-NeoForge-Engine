package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.pathfinder.Path;

import java.util.ArrayList;
import java.util.List;

public final class CrowdPrecompute {

    // The dense-sector split: 80 zombies in one region collapse execution onto a single
    // thread by design (spatial correctness), but the expensive part of their tick is
    // pure computation - A* over a frozen world. Phase A runs those computations across
    // the whole pool, phase B then ticks the region sequentially and the recomputePath
    // mixin serves the results from cache. Execution order stays untouched, only the
    // read-only math moved.
    public static List<Runnable> collect(ServerLevel level, List<List<Entity>> regions) {
        if (!AsyncEngineConfig.SPECULATIVE_PATH_PRECOMPUTE.get()) return List.of();

        int threshold = AsyncEngineConfig.CROWD_REGION_THRESHOLD.get();
        int budget = AsyncEngineConfig.PRECOMPUTE_MAX_PER_TICK.get();
        if (budget <= 0) budget = Integer.MAX_VALUE;

        List<Runnable> tasks = new ArrayList<>();

        for (List<Entity> region : regions) {
            if (region.size() < threshold) continue;

            for (Entity e : region) {
                if (tasks.size() >= budget) return tasks;
                if (!(e instanceof Mob mob) || mob.isRemoved()) continue;
                if (!(mob.getNavigation() instanceof PathNavSnoop snoop)) continue;
                // hasDelayedRecomputation == vanilla wanted to repath but got throttled.
                // That is the precise population worth speculating for: the target is
                // already known and the recompute WILL happen next window anyway.
                if (!snoop.asyncengine$wantsPrecompute()) continue;

                BlockPos target = snoop.asyncengine$target();
                if (target == null) continue;
                BlockPos frozenTarget = target.immutable();
                int reach = snoop.asyncengine$reach();

                tasks.add(() -> {
                    // full worker context: world reads go through the read cache, random
                    // through the per-thread source, and should some modded NodeEvaluator
                    // decide to write blocks (it shouldn't), the DeltaBuffer catches it.
                    ThreadContext.setAsyncWorker(-2);
                    try {
                        Path p = mob.getNavigation().createPath(frozenTarget, reach);
                        if (p != null) CrowdPathCache.offer(mob, frozenTarget, p);
                    } catch (Exception ignored) {
                        // speculative - a failed precompute is just a cache miss, never fatal
                    } finally {
                        ThreadContext.reset();
                    }
                });
            }
        }
        return tasks;
    }

    private CrowdPrecompute() {}
}
