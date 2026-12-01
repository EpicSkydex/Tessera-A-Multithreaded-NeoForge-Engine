package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.compat.CreateKineticAffinity;
import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import com.epicskydex.asyncengine.mixin.accessor.LevelAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;

public final class BlockEntityScheduler {

    private static final Logger LOGGER = LogManager.getLogger("AsyncEngine|BlockEntity");

    private static final int MIN_BE_REGION_SIZE = 3;

    private static final ConcurrentLinkedQueue<Runnable> DEFERRED_OPS =
        new ConcurrentLinkedQueue<>();

    public static List<CompletableFuture<Void>> dispatch(
            ServerLevel level,
            ExecutorService virtualPool) {

        List<TickingBlockEntity> tickers =
            ((LevelAccessor) level).asyncengine_getBlockEntityTickers();

        if (tickers.isEmpty()) return Collections.emptyList();

        Map<Long, List<TickingBlockEntity>> chunkToTickers = new HashMap<>();
        for (TickingBlockEntity ticker : tickers) {
            if (ticker.isRemoved()) continue;
            BlockPos pos = ticker.getPos();
            if (pos == null) continue;
            long key = ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
            chunkToTickers.computeIfAbsent(key, k -> new ArrayList<>()).add(ticker);
        }

        if (chunkToTickers.isEmpty()) return Collections.emptyList();

        List<Long> chunkKeys = new ArrayList<>(chunkToTickers.keySet());
        int n = chunkKeys.size();
        int[] parent = new int[n], rank = new int[n];
        Map<Long, Integer> idx = new HashMap<>(n * 2);
        for (int i = 0; i < n; i++) { parent[i] = i; idx.put(chunkKeys.get(i), i); }

        for (int i = 0; i < n; i++) {
            long key = chunkKeys.get(i);
            int cx = ChunkPos.getX(key), cz = ChunkPos.getZ(key);
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    Integer nb = idx.get(ChunkPos.asLong(cx + dx, cz + dz));
                    if (nb != null) union(parent, rank, i, nb);
                }
            }
        }

        // Kinetic networks routinely span further than the 2-chunk merge radius (long
        // shafts, chain drives, a single train track network). Two halves of the same
        // network on two threads is exactly the KineticNetwork HashMap corruption the
        // May profiler session proved - so union every chunk that shares a network id.
        // Runs on main, before fan-out, so getBlockEntity() here is safe.
        // Dormant in practice while asyncBlockEntitiesEnabled stays false; this is the
        // groundwork for turning it back on.
        if (AsyncEngineConfig.KINETIC_NETWORK_AFFINITY.get() && CreateKineticAffinity.available()) {
            Map<Long, Integer> netToChunk = new HashMap<>();
            for (TickingBlockEntity ticker : tickers) {
                if (ticker.isRemoved()) continue;
                String type = ticker.getType();
                if (type == null || !type.startsWith("create:")) continue;
                BlockPos pos = ticker.getPos();
                if (pos == null) continue;
                Long netId = CreateKineticAffinity.networkIdOf(level.getBlockEntity(pos));
                if (netId == null) continue;
                Integer chunkIdx = idx.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
                if (chunkIdx == null) continue;
                Integer first = netToChunk.putIfAbsent(netId, chunkIdx);
                if (first != null) union(parent, rank, first, chunkIdx);
            }
        }

        Map<Integer, List<TickingBlockEntity>> regions = new HashMap<>();
        for (int i = 0; i < n; i++) {
            int root = find(parent, i);
            regions.computeIfAbsent(root, r -> new ArrayList<>())
                   .addAll(chunkToTickers.get(chunkKeys.get(i)));
        }

        List<CompletableFuture<Void>> futures = new ArrayList<>(regions.size());

        for (Map.Entry<Integer, List<TickingBlockEntity>> entry : regions.entrySet()) {
            List<TickingBlockEntity> region = entry.getValue();
            int regionId = entry.getKey();

            if (region.size() < MIN_BE_REGION_SIZE) {
                for (TickingBlockEntity t : region) tickSafe(t, "be-inline");
                continue;
            }

            futures.add(CompletableFuture.runAsync(() -> {
                ThreadContext.setAsyncWorker(regionId + 100_000);
                try {
                    for (TickingBlockEntity t : region) {
                        if (!t.isRemoved()) tickSafe(t, "be-region-" + regionId);
                    }
                } finally {
                    ThreadContext.reset();
                }
            }, virtualPool));
        }

        return futures;
    }

    private static void tickSafe(TickingBlockEntity ticker, String ctx) {
        try {
            ticker.tick();
        } catch (Exception ex) {
            LOGGER.error("[AsyncEngine|BlockEntity] Tick failed at {} in {}: {}",
                ticker.getPos(), ctx, ex.getMessage(), ex);
        }
    }

    public static void flushDeferred(ServerLevel level) {
        Runnable op;
        while ((op = DEFERRED_OPS.poll()) != null) {
            try {
                op.run();
            } catch (Exception ex) {
                LOGGER.error("[AsyncEngine|BlockEntity] Deferred op failed: {}", ex.getMessage(), ex);
            }
        }
    }

    public static void enqueueDeferred(Runnable op) {
        DEFERRED_OPS.add(op);
    }

    private static int find(int[] p, int i) {
        if (p[i] != i) p[i] = find(p, p[i]);
        return p[i];
    }
    private static void union(int[] p, int[] r, int a, int b) {
        int ra = find(p, a), rb = find(p, b);
        if (ra == rb) return;
        if      (r[ra] < r[rb]) p[ra] = rb;
        else if (r[ra] > r[rb]) p[rb] = ra;
        else                    { p[rb] = ra; r[ra]++; }
    }

    private BlockEntityScheduler() {}
}
