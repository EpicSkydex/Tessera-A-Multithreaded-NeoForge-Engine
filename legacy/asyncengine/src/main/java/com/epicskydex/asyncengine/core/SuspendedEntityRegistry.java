package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.Asyncengine;
import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import net.minecraft.world.entity.Entity;

import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class SuspendedEntityRegistry {

    private static final Set<UUID> SUSPENDED = Collections.newSetFromMap(new ConcurrentHashMap<>());

    public static void suspend(Entity entity, Throwable cause) {
        boolean added = SUSPENDED.add(entity.getUUID());
        if (added && AsyncEngineConfig.LOG_SUSPENDED_ENTITIES.get()) {
            Asyncengine.LOGGER.warn(
                "[AsyncEngine] Entity '{}' (UUID: {}, class: {}) suspended at {} - cause: {}",
                entity.getDisplayName().getString(),
                entity.getUUID(),
                entity.getClass().getName(),
                entity.blockPosition(),
                cause.getMessage()
            );
        }
    }

    public static boolean isSuspended(Entity entity) {
        return SUSPENDED.contains(entity.getUUID());
    }

    public static void revive(UUID uuid) {
        if (SUSPENDED.remove(uuid)) {
            Asyncengine.LOGGER.info("[AsyncEngine] Entity {} reactivated.", uuid);
        }
    }

    public static void clearAll() { SUSPENDED.clear(); }
    public static int count() { return SUSPENDED.size(); }
    public static Set<UUID> getAll() { return Collections.unmodifiableSet(SUSPENDED); }
}

