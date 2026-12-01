package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.Asyncengine;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

public final class DeferredSpawnQueue {

    private record PendingSpawn(ServerLevel level, Entity entity) {}

    private static final Queue<PendingSpawn> QUEUE = new ConcurrentLinkedQueue<>();
    private static volatile int flushedThisTick = 0;

    public static void enqueue(ServerLevel level, Entity entity) {
        QUEUE.add(new PendingSpawn(level, entity));
    }

    public static void flush() {
        flushedThisTick = 0;
        PendingSpawn pending;
        while ((pending = QUEUE.poll()) != null) {
            try {
                pending.level().addFreshEntity(pending.entity());
                flushedThisTick++;
            } catch (Exception e) {
                Asyncengine.LOGGER.error(
                    "[AsyncEngine|SpawnQueue] Failed to spawn deferred entity [{}]: {}",
                    pending.entity().getType().toShortString(), e.getMessage(), e
                );
            }
        }
        if (flushedThisTick > 0) {
            Asyncengine.LOGGER.debug(
                "[AsyncEngine|SpawnQueue] Flushed {} deferred entity spawn(s).",
                flushedThisTick
            );
        }
    }

    public static boolean isEmpty() { return QUEUE.isEmpty(); }
    public static int lastFlushCount() { return flushedThisTick; }

    private DeferredSpawnQueue() {}
}

