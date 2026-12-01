package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.Asyncengine;
import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.entity.EntityTickList;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.function.Consumer;

public final class AsyncTickDispatcher {

    private static final Logger LOGGER = LogManager.getLogger("AsyncEngine|Dispatch");

    private static volatile ForkJoinPool ENTITY_POOL;

    private static final Set<EntityType<?>> WARMED_TYPES = new HashSet<>();

    private static volatile ExecutorService VIRTUAL_POOL;

    private static final int MIN_REGION_SIZE = 4;

    public static void init() {
        if (ENTITY_POOL != null) return;

        int workers = CpuTopology.computeAndCache();

        ENTITY_POOL = new ForkJoinPool(
            workers,
            pool -> {
                ForkJoinWorkerThread t =
                    ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
                t.setName("asyncengine-entity-" + t.getPoolIndex());
                CpuMonitor.registerWorker(t);
                return t;
            },
            (thread, ex) -> LOGGER.error(
                "[AsyncEngine] Uncaught in {}: {}", thread.getName(), ex.getMessage(), ex),
            true
        );

        VIRTUAL_POOL = Executors.newVirtualThreadPerTaskExecutor();

        LOGGER.info(
            "[AsyncEngine] Dispatcher ready. ForkJoinPool: {} workers. " +
            "VirtualPool: unlimited virtual threads (Java 21 Project Loom).",
            workers
        );
    }

    public static void shutdown() {
        if (ENTITY_POOL != null && !ENTITY_POOL.isShutdown()) {
            ENTITY_POOL.shutdown();
            ENTITY_POOL = null;
        }
        if (VIRTUAL_POOL != null && !VIRTUAL_POOL.isShutdown()) {
            VIRTUAL_POOL.shutdown();
            VIRTUAL_POOL = null;
        }
        CpuTopology.reset();
        WARMED_TYPES.clear();
        CrowdPathCache.clear();
        InsideEffectRelay.clear();
        LOGGER.info("[AsyncEngine] Dispatcher shut down.");
    }

    public static void dispatchEntityTick(
            ServerLevel level,
            EntityTickList tickList,
            Consumer<Entity> consumer) {

        if (ENTITY_POOL == null) {
            tickList.forEach(consumer);
            return;
        }

        if (!AdaptiveController.isAsyncEntityTickingEnabled()) {
            tickList.forEach(consumer);
            flushDeferred();
            return;
        }

        if (TelemetrySystem.getCurrentTick() < AsyncEngineConfig.WARMUP_TICKS.get()) {
            tickList.forEach(consumer);
            flushDeferred();
            return;
        }

        boolean perTypeWarmup = AsyncEngineConfig.PER_TYPE_WARMUP.get();

        List<Entity> syncEntities  = new ArrayList<>();
        List<Entity> asyncEntities = new ArrayList<>();

        tickList.forEach(entity -> {
            if (perTypeWarmup && WARMED_TYPES.add(entity.getType()))
                syncEntities.add(entity);
            else if (SyncEntityRegistry.isSynchronized(entity))
                syncEntities.add(entity);
            else
                asyncEntities.add(entity);
        });

        for (Entity e : syncEntities) {
            tickSafe(consumer, e, "sync-entity");
        }

        if (asyncEntities.isEmpty()) {
            flushDeferred();
            return;
        }

        RegionGraph.PartitionResult partition =
            RegionGraph.partition(asyncEntities, RegionGraph.DEFAULT_MERGE_RADIUS);

        List<List<Entity>> regions = partition.regions();

        TelemetrySystem.recordRegionTick(regions.size(), asyncEntities.size());

        // Phase A: speculative path precompute for crowded regions. Deliberately runs
        // BEFORE the single-region check below - one dense sector is exactly the case
        // where execution collapses onto a single thread, so the A* math is the only
        // part left that can still go wide.
        List<Runnable> precompute = CrowdPrecompute.collect(level, regions);
        if (!precompute.isEmpty()) {
            List<CompletableFuture<Void>> preFutures = new ArrayList<>(precompute.size());
            for (Runnable task : precompute) {
                preFutures.add(CompletableFuture.runAsync(task, ENTITY_POOL));
            }
            for (CompletableFuture<Void> f : preFutures) {
                joinSafe(f, "crowd precompute");
            }
        }

        if (regions.size() <= 1) {
            for (List<Entity> region : regions) {
                for (Entity e : region) tickSafe(consumer, e, "single-region-inline");
            }
            flushDeferred();
            return;
        }

        List<CompletableFuture<Void>> entityFutures = new ArrayList<>(regions.size());

        for (int r = 0; r < regions.size(); r++) {
            List<Entity> region = regions.get(r);
            if (region.isEmpty()) continue;

            if (region.size() < MIN_REGION_SIZE) {
                for (Entity e : region) tickSafe(consumer, e, "tiny-region");
                continue;
            }

            final int regionId = r;
            entityFutures.add(
                CompletableFuture.runAsync(
                    () -> {
                        ThreadContext.setAsyncWorker(regionId);
                        try {
                            for (Entity entity : region) {
                                tickSafe(consumer, entity, "entity-region-" + regionId);
                            }
                        } finally {
                            ThreadContext.reset();
                        }
                    },
                    ENTITY_POOL
                )
            );
        }

        // Only spin a virtual thread when there is actually pending nav work. The producer
        // (NavigationScheduler.requestPath) currently has no callers, so this stayed an
        // every-tick CompletableFuture allocation that drained an empty queue. The guard
        // keeps the scheduler dormant until something feeds it, at zero per-tick cost.
        CompletableFuture<Void> navFuture =
            (NavigationScheduler.isEnabled() && NavigationScheduler.pendingCount() > 0)
                ? CompletableFuture.runAsync(NavigationScheduler::processPendingRequests, VIRTUAL_POOL)
                : CompletableFuture.completedFuture(null);

        for (CompletableFuture<Void> future : entityFutures) {
            joinSafe(future, "entity region");
        }
        joinSafe(navFuture, "navigation");

        flushDeferred();
        NavigationScheduler.applyResults(level);
    }

    public static void dispatchBlockEntityTick(ServerLevel level) {
        if (VIRTUAL_POOL == null) return;

        List<CompletableFuture<Void>> futures =
            BlockEntityScheduler.dispatch(level, VIRTUAL_POOL);

        for (CompletableFuture<Void> f : futures) {
            joinSafe(f, "block-entity region");
        }

        BlockEntityScheduler.flushDeferred(level);
    }

    private static void tickSafe(Consumer<Entity> consumer, Entity entity, String ctx) {
        try {
            consumer.accept(entity);
        } catch (Exception ex) {
            LOGGER.error("[AsyncEngine] Tick failed [{}] in {}: {}",
                entity.getType().toShortString(), ctx, ex.getMessage(), ex);
        }
    }

    private static void joinSafe(CompletableFuture<?> future, String label) {
        try {
            future.join();
        } catch (CompletionException ex) {
            LOGGER.error(
                "[AsyncEngine] {} phase failed at sync barrier — " +
                "affected entities/block-entities skipped this tick: {}",
                label, ex.getCause() != null ? ex.getCause().getMessage() : ex.getMessage()
            );
        }
    }

    private static void flushDeferred() {
        if (!DeferredRemovalQueue.isEmpty()) DeferredRemovalQueue.flush();
        if (!DeferredSpawnQueue.isEmpty())   DeferredSpawnQueue.flush();
        // entityInside contacts from workers run here, on main, against the still-frozen
        // world state of this tick - before the DeltaBuffer flush at ServerTickEvent.Post.
        if (!InsideEffectRelay.isEmpty())    InsideEffectRelay.drain();
        // anything not stolen during phase B is stale next tick (mob died, goal switched)
        CrowdPathCache.endOfTick();
    }

    public static ForkJoinPool  getEntityPool()  { return ENTITY_POOL;  }
    public static ExecutorService getVirtualPool() { return VIRTUAL_POOL; }

    private AsyncTickDispatcher() {}
}
