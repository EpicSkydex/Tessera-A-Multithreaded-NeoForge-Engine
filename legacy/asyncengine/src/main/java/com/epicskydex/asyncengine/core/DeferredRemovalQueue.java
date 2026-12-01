package com.epicskydex.asyncengine.core;

import net.minecraft.world.entity.Entity;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

public final class DeferredRemovalQueue {

    private static final Queue<PendingRemoval> QUEUE = new ConcurrentLinkedQueue<>();

    public record PendingRemoval(Entity entity, Entity.RemovalReason reason) {}

    public static void enqueue(Entity entity, Entity.RemovalReason reason) {
        QUEUE.add(new PendingRemoval(entity, reason));
    }

    public static void flush() {
        PendingRemoval pending;
        while ((pending = QUEUE.poll()) != null) {

            if (!pending.entity().isRemoved()) {
                pending.entity().setRemoved(pending.reason());
            }
        }
    }

    public static boolean isEmpty() {
        return QUEUE.isEmpty();
    }

    private DeferredRemovalQueue() {}
}

