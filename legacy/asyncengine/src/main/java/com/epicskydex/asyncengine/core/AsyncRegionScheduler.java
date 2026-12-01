package com.epicskydex.asyncengine.core;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;

import java.util.concurrent.ForkJoinPool;
import java.util.function.Consumer;

public final class AsyncRegionScheduler {

    public static void initPool() {
        AsyncTickDispatcher.init();
    }

    public static ForkJoinPool getPool() {
        return AsyncTickDispatcher.getEntityPool();
    }

    public static void tickEntitiesParallel(
            ServerLevel level,
            EntityTickList tickList,
            Consumer<Entity> consumer) {
        AsyncTickDispatcher.dispatchEntityTick(level, tickList, consumer);
    }

    public static void shutdown() {
        AsyncTickDispatcher.shutdown();
    }

    private AsyncRegionScheduler() {}
}

