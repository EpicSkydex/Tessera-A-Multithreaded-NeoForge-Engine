package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import java.util.LinkedHashMap;
import java.util.Map;

public class ReadCacheUtil {

    private static final ThreadLocal<Map<BlockPos, BlockState>> CACHE =
        ThreadLocal.withInitial(() -> new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<BlockPos, BlockState> eldest) {
                int maxSize = AsyncEngineConfig.READ_CACHE_SIZE_PER_WORKER.get();
                return maxSize > 0 && size() > maxSize;
            }
        });

    public static void clearCache() {
        CACHE.get().clear();
    }

    public static boolean containsKey(BlockPos pos) {
        return CACHE.get().containsKey(pos);
    }

    public static BlockState get(BlockPos pos) {
        return CACHE.get().get(pos);
    }

    public static void put(BlockPos pos, BlockState state) {
        CACHE.get().put(pos, state);
    }
}

