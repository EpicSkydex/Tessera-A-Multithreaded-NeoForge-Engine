package com.epicskydex.asyncengine.core;
import com.epicskydex.asyncengine.core.FlushPhase;
import com.epicskydex.asyncengine.core.TelemetrySystem;
import com.epicskydex.asyncengine.core.AdaptiveController;

import com.epicskydex.asyncengine.Asyncengine;
import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

public class DeltaBuffer {

    private static final Map<ResourceKey<Level>, DeltaBuffer> BUFFERS = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<BlockPos, BlockUpdateEntry> pendingBlocks    = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<NeighborUpdate>         pendingNeighbors = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<ExplosionResult>        pendingExplosions= new ConcurrentLinkedQueue<>();

    private final ArrayDeque<BlockUpdateEntry>   carryOverBlocks    = new ArrayDeque<>();
    private final ArrayDeque<NeighborUpdate>     carryOverNeighbors = new ArrayDeque<>();
    private final ArrayDeque<ExplosionResult>    carryOverExplosions= new ArrayDeque<>();
    private final ConcurrentHashMap<BlockPos, BlockState> carryOverIndex = new ConcurrentHashMap<>();

    volatile FlushPhase flushPhase = FlushPhase.IDLE;

    private final ArrayDeque<BlockUpdateEntry> cascadeBuffer = new ArrayDeque<>();

    private final FlushMetrics metrics = new FlushMetrics();
    private int resyncsThisTick = 0;
    private volatile ServerLevel boundLevel;

    public static DeltaBuffer get(ServerLevel level) {
        return BUFFERS.computeIfAbsent(level.dimension(), k -> {
            DeltaBuffer buf = new DeltaBuffer();
            buf.boundLevel = level;
            return buf;
        });
    }

    public void bufferBlockUpdate(BlockPos pos, BlockState state, int flags) {
        if (!AsyncEngineConfig.BUFFER_BLOCK_UPDATES.get()) return;

        FlushPhase phase = this.flushPhase;
        if (phase == FlushPhase.PHASE2_EFFECTS) {

            cascadeBuffer.add(new BlockUpdateEntry(state, flags, pos.immutable()));
            Asyncengine.LOGGER.debug(
                "[AsyncEngine|Reentrancy] setBlock() during PHASE2 at {} - redirected to CascadeBuffer.",
                pos
            );
            return;
        }

        pendingBlocks.put(pos.immutable(), new BlockUpdateEntry(state, flags, pos.immutable()));
    }

    public void bufferNeighborUpdate(BlockPos p, BlockPos fp) {
        if (!AsyncEngineConfig.BUFFER_NEIGHBOR_UPDATES.get()) return;
        pendingNeighbors.add(new NeighborUpdate(p.immutable(), fp.immutable()));
    }
    public void bufferExplosionResult(ExplosionResult r)  { pendingExplosions.add(r); }

    public BlockState getBufferedBlockState(BlockPos pos) {
        BlockUpdateEntry cur = pendingBlocks.get(pos);
        if (cur != null) return cur.state();
        return carryOverIndex.get(pos);
    }

    public static int evictChunk(ServerLevel level, ChunkPos chunkPos) {
        DeltaBuffer buf = BUFFERS.get(level.dimension());
        if (buf == null) return 0;
        AtomicInteger count = new AtomicInteger(0);

        // Only the two ConcurrentHashMaps are touched here. ChunkEvent.Unload can fire off
        // the main thread under C2ME, so mutating the plain ArrayDeques (carryOverBlocks,
        // cascadeBuffer) from here would race the main-thread flush() that iterates them.
        // We don't need to: flush() already drops any entry whose chunk isn't loaded via its
        // isChunkLoaded() guard, so stale deque entries for this chunk are discarded lazily
        // on the next flush without a cross-thread write.
        buf.pendingBlocks.entrySet().removeIf(e -> {
            if (new ChunkPos(e.getKey()).equals(chunkPos)) { count.incrementAndGet(); return true; }
            return false;
        });
        buf.carryOverIndex.entrySet().removeIf(e -> {
            if (new ChunkPos(e.getKey()).equals(chunkPos)) { count.incrementAndGet(); return true; }
            return false;
        });

        return count.get();
    }

    public void flush() {
        long startNs = System.nanoTime();
        int budgetMs = AsyncEngineConfig.FLUSH_BUDGET_MS.get();
        int override = AdaptiveController.getEffectiveFlushBudgetMs();
        if (override >= 0) budgetMs = override;
        long budgetNs = budgetMs > 0 ? budgetMs * 1_000_000L : Long.MAX_VALUE;

        metrics.reset();
        int bufSnap = pendingBlocks.size();

        flushCarryOvers(startNs, budgetNs);

        long elapsed = System.nanoTime() - startNs;

        flushPhase = FlushPhase.PHASE1_STATES;
        if (elapsed < budgetNs) elapsed = flushBlockStates(startNs, budgetNs);
        else carryOverAllBlocks();

        flushPhase = FlushPhase.PHASE2_EFFECTS;
        if (elapsed < budgetNs) elapsed = flushNeighborUpdates(startNs, budgetNs);
        else carryOverAllNeighbors();

        if (elapsed < budgetNs) flushExplosions(startNs, budgetNs);
        else carryOverAllExplosions();

        flushPhase = FlushPhase.IDLE;
        flushCascadeBuffer();

        long totalNs = System.nanoTime() - startNs;
        metrics.totalNs = totalNs;
        logMetrics(budgetMs, totalNs, bufSnap);
    }

    private void flushCarryOvers(long startNs, long budgetNs) {
        int max = AsyncEngineConfig.CARRY_OVER_MAX_PER_TICK.get();
        int done = 0;
        BlockUpdateEntry e;
        while ((e = carryOverBlocks.peek()) != null) {
            if (budgetNs < Long.MAX_VALUE && System.nanoTime() - startNs >= budgetNs / 2) break;
            if (max > 0 && done >= max) break;
            carryOverBlocks.poll();
            if (!isChunkLoaded(e.pos())) { carryOverIndex.remove(e.pos()); metrics.chunkEvictions++; continue; }
            try {
                boundLevel.setBlock(e.pos(), e.state(), e.flags() & ~Block.UPDATE_NEIGHBORS);
                carryOverIndex.remove(e.pos());
                TelemetrySystem.recordCarryOverFlushed();
                metrics.blocksFlushed++;
            } catch (Exception ex) { logErr("Carry-Over", e.pos(), ex); }
            done++;
        }
        metrics.carryOversProcessed = done;
    }

    private long flushBlockStates(long startNs, long budgetNs) {
        List<Map.Entry<BlockPos, BlockUpdateEntry>> entries = new ArrayList<>(pendingBlocks.entrySet());
        pendingBlocks.clear();

        for (int i = 0; i < entries.size(); i++) {
            long elapsed = System.nanoTime() - startNs;
            if (budgetNs < Long.MAX_VALUE && elapsed >= budgetNs) {
                for (int j = i; j < entries.size(); j++) {
                    Map.Entry<BlockPos, BlockUpdateEntry> rem = entries.get(j);
                    carryOverBlocks.add(rem.getValue());
                    carryOverIndex.put(rem.getKey(), rem.getValue().state());
                    metrics.carryOversCreated++;
                    TelemetrySystem.recordCarryOverCreated(TelemetrySystem.getCurrentTick());
                    sendClientResync(rem.getKey());
                }
                return elapsed;
            }
            BlockPos pos = entries.get(i).getKey();
            BlockUpdateEntry entry = entries.get(i).getValue();
            if (!isChunkLoaded(pos)) { metrics.chunkEvictions++; continue; }
            try {

                boundLevel.setBlock(pos, entry.state(), entry.flags() & ~Block.UPDATE_NEIGHBORS);
                metrics.blocksFlushed++;

                if ((entry.flags() & Block.UPDATE_NEIGHBORS) != 0) {
                    for (Direction dir : Direction.values()) {
                        BlockPos nb = pos.relative(dir);
                        if (isChunkLoaded(nb)) pendingNeighbors.add(new NeighborUpdate(nb, pos));
                    }
                }
            } catch (Exception ex) { logErr("Block-State", pos, ex); }
        }
        return System.nanoTime() - startNs;
    }

    private long flushNeighborUpdates(long startNs, long budgetNs) {
        NeighborUpdate u;
        while ((u = pendingNeighbors.poll()) != null) {
            long elapsed = System.nanoTime() - startNs;
            if (budgetNs < Long.MAX_VALUE && elapsed >= budgetNs) {
                carryOverNeighbors.add(u);
                while ((u = pendingNeighbors.poll()) != null) { carryOverNeighbors.add(u); metrics.carryOversCreated++; }
                return elapsed;
            }
            applyNeighborUpdate(u);
        }

        NeighborUpdate co;
        while ((co = carryOverNeighbors.peek()) != null) {
            if (budgetNs < Long.MAX_VALUE && System.nanoTime() - startNs >= budgetNs) break;
            carryOverNeighbors.poll();
            applyNeighborUpdate(co);
        }
        return System.nanoTime() - startNs;
    }

    private void flushExplosions(long startNs, long budgetNs) {
        ExplosionResult r;
        while ((r = pendingExplosions.poll()) != null) {
            if (budgetNs < Long.MAX_VALUE && System.nanoTime() - startNs >= budgetNs) {
                carryOverExplosions.add(r);
                while ((r = pendingExplosions.poll()) != null) { carryOverExplosions.add(r); metrics.carryOversCreated++; }
                return;
            }
            try { r.apply(boundLevel); metrics.explosionsFlushed++; }
            catch (Exception ex) { Asyncengine.LOGGER.error("[AsyncEngine] Explosion-Flush: {}", ex.getMessage()); }
        }
    }

    private void flushCascadeBuffer() {
        if (cascadeBuffer.isEmpty()) return;
        int count = cascadeBuffer.size();
        BlockUpdateEntry e;
        while ((e = cascadeBuffer.poll()) != null) {
            if (!isChunkLoaded(e.pos())) continue;
            try {

                boundLevel.setBlock(e.pos(), e.state(), e.flags());
                metrics.cascadeApplied++;
            } catch (Exception ex) { logErr("Cascade", e.pos(), ex); }
        }
        if (count > 0) {
            Asyncengine.LOGGER.debug(
                "[AsyncEngine|Reentrancy] {} cascade buffer entries applied directly.", count);
        }
    }

    private void applyNeighborUpdate(NeighborUpdate u) {
        if (!isChunkLoaded(u.pos())) { metrics.chunkEvictions++; return; }
        try {
            net.minecraft.world.level.block.Block fromBlock = boundLevel.getBlockState(u.fromPos()).getBlock();
            boundLevel.neighborChanged(u.pos(), fromBlock, u.fromPos());
            metrics.neighborsFlushed++;
        } catch (Exception ex) {
            Asyncengine.LOGGER.error("[AsyncEngine] Neighbor-Update: {}", ex.getMessage());
        }
    }

    private boolean isChunkLoaded(BlockPos pos) {
        return pos != null && boundLevel.isLoaded(pos);
    }

    private void sendClientResync(BlockPos pos) {
        try {
            boundLevel.getChunkSource().blockChanged(pos);
            resyncsThisTick++;
            TelemetrySystem.recordClientResync();
        } catch (Exception e) { Asyncengine.LOGGER.error("[AsyncEngine] Resync: {}", e.getMessage()); }
    }

    private void carryOverAllBlocks() {
        pendingBlocks.forEach((pos, e) -> {
            carryOverBlocks.add(e);
            carryOverIndex.put(pos, e.state());
            metrics.carryOversCreated++;
            TelemetrySystem.recordCarryOverCreated(TelemetrySystem.getCurrentTick());
            sendClientResync(pos);
        });
        pendingBlocks.clear();
    }
    private void carryOverAllNeighbors() {
        NeighborUpdate u; while ((u = pendingNeighbors.poll()) != null) { carryOverNeighbors.add(u); metrics.carryOversCreated++; }
    }
    private void carryOverAllExplosions() {
        ExplosionResult r; while ((r = pendingExplosions.poll()) != null) { carryOverExplosions.add(r); metrics.carryOversCreated++; }
    }

    private void logErr(String ctx, BlockPos pos, Exception ex) {
        Asyncengine.LOGGER.error("[AsyncEngine] {} flush error at {}: {}", ctx, pos, ex.getMessage());
    }

    private void logMetrics(int budgetMs, long totalNs, int bufSnap) {
        double ms = totalNs / 1_000_000.0;
        TelemetrySystem.recordFlush(totalNs, bufSnap, metrics.carryOversCreated,
            carryOverIndex.size(), resyncsThisTick);
        resyncsThisTick = 0;

        if (metrics.cascadeApplied > 0)
            Asyncengine.LOGGER.info("[AsyncEngine] {} Reentrancy-Cascade-Writes direkt angewendet.", metrics.cascadeApplied);
        if (metrics.chunkEvictions > 0)
            Asyncengine.LOGGER.info("[AsyncEngine] {} entries discarded due to chunk eviction.", metrics.chunkEvictions);

        boolean exceeded = budgetMs > 0 && ms > budgetMs;
        if (exceeded && AsyncEngineConfig.WARN_FLUSH_BUDGET_EXCEEDED.get()) {
            Asyncengine.LOGGER.warn(
                "[AsyncEngine] Budget {}ms > {}ms | B={} N={} Expl={} CO={} Casc={} Evict={}",
                String.format("%.2f", ms), budgetMs, metrics.blocksFlushed, metrics.neighborsFlushed,
                metrics.explosionsFlushed, metrics.carryOversCreated,
                metrics.cascadeApplied, metrics.chunkEvictions
            );
        } else if (AsyncEngineConfig.LOG_FLUSH_METRICS.get()) {
            Asyncengine.LOGGER.debug(
                "[AsyncEngine] Flush {}ms B={} N={} CO={} Casc={} Evict={}",
                String.format("%.2f", ms), metrics.blocksFlushed, metrics.neighborsFlushed,
                metrics.carryOversCreated, metrics.cascadeApplied, metrics.chunkEvictions
            );
        }
    }

    public static void flushAll() {
        BUFFERS.forEach((k, buf) -> { try { buf.flush(); } catch (Exception e) {
            Asyncengine.LOGGER.error("[AsyncEngine] FlushAll '{}': {}", k.location(), e.getMessage());
        }});
    }

    public static void clearAll() {
        BUFFERS.values().forEach(b -> {
            b.pendingBlocks.clear();
            b.pendingNeighbors.clear(); b.pendingExplosions.clear();
            b.carryOverBlocks.clear(); b.carryOverNeighbors.clear(); b.carryOverExplosions.clear();
            b.carryOverIndex.clear(); b.cascadeBuffer.clear();
            b.flushPhase = FlushPhase.IDLE;
        });
        BUFFERS.clear();
    }

    public record BlockUpdateEntry(BlockState state, int flags, BlockPos pos) {
        public BlockUpdateEntry(BlockState state, int flags) { this(state, flags, BlockPos.ZERO); }
    }
    public record NeighborUpdate(BlockPos pos, BlockPos fromPos) {}

    public static class ExplosionResult {
        private final List<BlockPos> blocks; private final float power; private final BlockPos center;
        public ExplosionResult(List<BlockPos> blocks, float power, BlockPos center) {
            this.blocks = List.copyOf(blocks); this.power = power; this.center = center;
        }
        public void apply(ServerLevel level) {
            for (BlockPos pos : blocks) {
                if (!level.isLoaded(pos)) continue;
                try { if (!level.isOutsideBuildHeight(pos)) level.destroyBlock(pos, true); }
                catch (Exception e) { Asyncengine.LOGGER.error("[AsyncEngine] destroyBlock {}: {}", pos, e.getMessage()); }
            }
        }
    }

    private static class FlushMetrics {
        int blocksFlushed, spawnsFlushed, removalsFlushed, neighborsFlushed,
            explosionsFlushed, carryOversCreated, carryOversProcessed,
            chunkEvictions, cascadeApplied;
        long totalNs;
        void reset() {
            blocksFlushed = spawnsFlushed = removalsFlushed = neighborsFlushed =
            explosionsFlushed = carryOversCreated = carryOversProcessed =
            chunkEvictions = cascadeApplied = 0; totalNs = 0;
        }
    }
}

