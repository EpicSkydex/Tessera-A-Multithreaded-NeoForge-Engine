package com.epicskydex.asyncengine.core;
import com.epicskydex.asyncengine.core.SuspendedEntityRegistry;

import com.epicskydex.asyncengine.Asyncengine;
import net.minecraft.world.entity.Entity;

public class AsyncEngineLogger {
    private AsyncEngineLogger() {}

    public static void logAndSuspendEntity(Entity entity, Throwable cause) {
        Asyncengine.LOGGER.error(
            "[AsyncEngine] Entity '{}' (UUID: {}) crashed in async context at {} - suspended.",
            entity.getClass().getSimpleName(), entity.getUUID(), entity.blockPosition()
        );
        Asyncengine.LOGGER.error("[AsyncEngine]  -> Cause:", cause);
        SuspendedEntityRegistry.suspend(entity, cause);
    }
}

