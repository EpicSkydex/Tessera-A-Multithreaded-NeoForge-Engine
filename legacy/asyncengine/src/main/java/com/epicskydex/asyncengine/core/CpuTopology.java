package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.Asyncengine;
import com.epicskydex.asyncengine.config.AsyncEngineConfig;

public final class CpuTopology {

    private static int cachedWorkers = -1;

    public static int logicalCores() {
        return Runtime.getRuntime().availableProcessors();
    }

    public static int computeAndCache() {
        if (cachedWorkers > 0) return cachedWorkers;

        int configured = AsyncEngineConfig.MAX_WORKER_THREADS.get();
        if (configured > 0) {
            cachedWorkers = configured;
            Asyncengine.LOGGER.info(
                "[AsyncEngine|CPU] Manual override: {} worker(s) on {} logical core(s).",
                cachedWorkers, logicalCores()
            );
            return cachedWorkers;
        }

        int cores   = logicalCores();
        cachedWorkers = Math.max(1, cores - 1);

        Asyncengine.LOGGER.info(
            "[AsyncEngine|CPU] Detected {} logical core(s). " +
            "Reserving 1 for the main thread (no cap) -> {} async worker(s).",
            cores, cachedWorkers
        );

        if (cores == 1) {
            Asyncengine.LOGGER.warn(
                "[AsyncEngine|CPU] Single-core server detected. " +
                "AsyncEngine uses 1 worker — parallelism gain will be minimal."
            );
        }

        return cachedWorkers;
    }

    public static int get() {
        return cachedWorkers > 0 ? cachedWorkers : 0;
    }

    public static void reset() {
        cachedWorkers = -1;
    }

    public static String summary() {
        int cores   = logicalCores();
        int workers = get();
        int configured = AsyncEngineConfig.MAX_WORKER_THREADS.get();
        String mode = configured > 0 ? "manual" : "auto";
        return String.format(
            "CPU: %d logical cores | %d async workers (%s) | 1 reserved for main thread",
            cores, workers, mode
        );
    }

    private CpuTopology() {}
}

