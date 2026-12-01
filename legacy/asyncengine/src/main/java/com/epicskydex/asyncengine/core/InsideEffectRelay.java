package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.LongAdder;

public final class InsideEffectRelay {

    private static final Logger LOGGER = LogManager.getLogger("AsyncEngine|InsideRelay");

    private record DeferredContact(ServerLevel level, BlockPos pos, BlockState state, Entity entity) {}

    private static final ConcurrentLinkedQueue<DeferredContact> QUEUE = new ConcurrentLinkedQueue<>();

    // Block -> defer yes/no. Registry key lookup + namespace compare only happens once
    // per block type, after that it's a single CHM hit on the hot path.
    private static final ConcurrentHashMap<Block, Boolean> NS_CACHE = new ConcurrentHashMap<>();

    public static final LongAdder DEFERRED_TOTAL = new LongAdder();

    public static boolean shouldDefer(Block block) {
        if (!AsyncEngineConfig.DEFER_INSIDE_EFFECTS.get()) return false;
        return NS_CACHE.computeIfAbsent(block, b -> {
            String ns = BuiltInRegistries.BLOCK.getKey(b).getNamespace();
            for (String entry : AsyncEngineConfig.INSIDE_DEFER_NAMESPACES.get()) {
                if (ns.equals(entry)) return true;
            }
            return false;
        });
        // known limit: NS_CACHE is not invalidated when the namespace list changes at
        // runtime - needs a restart. Good enough, the list basically never changes.
    }

    public static void enqueue(ServerLevel level, BlockPos pos, BlockState state, Entity entity) {
        QUEUE.add(new DeferredContact(level, pos, state, entity));
        DEFERRED_TOTAL.increment();
    }

    public static void drain() {
        DeferredContact c;
        while ((c = QUEUE.poll()) != null) {
            try {
                if (c.entity().isRemoved()) continue;
                // paranoid but cheap: the world was frozen during the worker phase, so the
                // block should be unchanged. If some main-thread path swapped it anyway
                // (command, plugin), skip instead of running belt logic on a dirt block.
                BlockState now = c.level().getBlockState(c.pos());
                if (now.getBlock() != c.state().getBlock()) continue;
                now.entityInside(c.level(), c.pos(), c.entity());
            } catch (Exception ex) {
                LOGGER.error("[AsyncEngine|InsideRelay] Deferred entityInside failed at {}: {}",
                    c.pos(), ex.getMessage(), ex);
            }
        }
    }

    public static boolean isEmpty() { return QUEUE.isEmpty(); }

    public static void clear() { QUEUE.clear(); }

    private InsideEffectRelay() {}
}
