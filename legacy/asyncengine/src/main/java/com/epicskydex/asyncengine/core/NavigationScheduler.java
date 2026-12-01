package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.Asyncengine;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.pathfinder.Path;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

public final class NavigationScheduler {

    private static volatile boolean enabled = true;

    public record PathRequest(
        Mob mob,
        double targetX, double targetY, double targetZ,
        int maxVisited
    ) {}

    private static final ConcurrentLinkedQueue<PathRequest> PENDING =
        new ConcurrentLinkedQueue<>();

    private static final ConcurrentHashMap<Integer, Path> RESULTS =
        new ConcurrentHashMap<>();

    public static void requestPath(Mob mob, double x, double y, double z, int maxVisited) {
        if (!enabled) return;
        PENDING.add(new PathRequest(mob, x, y, z, maxVisited));
    }

    public static void processPendingRequests() {
        PathRequest req;
        while ((req = PENDING.poll()) != null) {
            computePath(req);
        }
    }

    private static void computePath(PathRequest req) {
        try {
            if (req.mob().isRemoved()) return;

            Path path = req.mob().getNavigation().createPath(
                req.targetX(), req.targetY(), req.targetZ(), req.maxVisited()
            );
            if (path != null) {
                RESULTS.put(req.mob().getId(), path);
            }
        } catch (Exception ex) {
            Asyncengine.LOGGER.debug(
                "[AsyncEngine|Nav] Path computation failed for entity {}: {}",
                req.mob().getType().toShortString(), ex.getMessage()
            );
        }
    }

    public static void applyResults(ServerLevel level) {
        if (RESULTS.isEmpty()) return;
        for (Map.Entry<Integer, Path> entry : RESULTS.entrySet()) {
            try {
                var entity = level.getEntity(entry.getKey());
                if (entity instanceof Mob mob && !mob.isRemoved()) {
                    mob.getNavigation().moveTo(entry.getValue(), 1.0);
                }
            } catch (Exception ex) {
                Asyncengine.LOGGER.debug("[AsyncEngine|Nav] Path apply failed: {}", ex.getMessage());
            }
        }
        RESULTS.clear();
    }

    public static boolean isEnabled()      { return enabled; }
    public static void setEnabled(boolean e) { enabled = e; }
    public static int pendingCount()       { return PENDING.size(); }
    public static int resultCount()        { return RESULTS.size(); }

    private NavigationScheduler() {}
}

