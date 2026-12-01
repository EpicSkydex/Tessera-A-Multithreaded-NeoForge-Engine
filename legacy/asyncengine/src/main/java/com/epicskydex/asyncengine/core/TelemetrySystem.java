package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.Asyncengine;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

public class TelemetrySystem {

    public static volatile int REPORT_INTERVAL_TICKS      = 6000;
    public static volatile int CARRY_OVER_WARN_THRESHOLD  = 50;
    public static volatile int RESYNC_STORM_THRESHOLD     = 20;
    public static volatile int SUSPENSION_SPIKE_THRESHOLD = 10;
    public static volatile int MAX_CARRY_OVER_AGE_TICKS   = 5;

    private static volatile long currentTick = 0;

    private static final AtomicLong flushDurationNsTotal = new AtomicLong(0);
    private static final AtomicLong flushCount           = new AtomicLong(0);
    private static volatile long flushDurationNsMax  = 0;
    private static volatile long flushDurationNsLast = 0;

    private static volatile int carryOverDepthSnapshot = 0;
    private static volatile int clientResyncsThisTick  = 0;
    private static volatile int bufferEntriesAtFlush   = 0;
    private static volatile int regionCountLastTick    = 0;
    private static volatile int totalEntitiesTicked    = 0;

    private static final int    WINDOW               = 100;
    private static final long[] flushDurationsWindow = new long[WINDOW];
    private static final int[]  carryOverDepthWindow = new int[WINDOW];
    private static final int[]  resyncCountWindow    = new int[WINDOW];
    private static int windowIndex = 0;

    private static int  suspensionsThisWindow = 0;
    private static long lastSuspensionCount   = 0;

    private static volatile long oldestCarryOverCreatedTick = Long.MAX_VALUE;

    public static void recordFlush(long durationNs, int bufferEntries, int carryOversCreated,
                                   int carryOverDepth, int resyncsIssued) {
        flushDurationNsTotal.addAndGet(durationNs);
        flushCount.incrementAndGet();
        flushDurationNsLast = durationNs;
        if (durationNs > flushDurationNsMax) flushDurationNsMax = durationNs;

        carryOverDepthSnapshot = carryOverDepth;
        clientResyncsThisTick  = resyncsIssued;
        bufferEntriesAtFlush   = bufferEntries;

        flushDurationsWindow[windowIndex] = durationNs;
        carryOverDepthWindow[windowIndex] = carryOverDepth;
        resyncCountWindow[windowIndex]    = resyncsIssued;
    }

    public static void recordRegionTick(int regionCount, int entityCount) {
        regionCountLastTick = regionCount;
        totalEntitiesTicked = entityCount;
    }

    public static int getRegionCount() { return regionCountLastTick; }
    public static int getEntitiesTicked() { return totalEntitiesTicked; }

    public static void recordClientResync() { clientResyncsThisTick++; }

    public static void recordCarryOverCreated(long tick) {
        if (tick < oldestCarryOverCreatedTick) oldestCarryOverCreatedTick = tick;
    }

    public static long getCurrentTick() { return currentTick; }

    public static void recordCarryOverFlushed() {
        oldestCarryOverCreatedTick = Long.MAX_VALUE;
    }

    public static void onTickEnd(long tick) {
        currentTick = tick;
        windowIndex = (int)(tick % WINDOW);

        long currentSuspensions = SuspendedEntityRegistry.count();
        suspensionsThisWindow  += (int)(currentSuspensions - lastSuspensionCount);
        lastSuspensionCount     = currentSuspensions;

        boolean hasAnomaly = detectActiveAnomalies();
        checkAnomalies(tick);

        int configBudget  = com.epicskydex.asyncengine.config.AsyncEngineConfig.FLUSH_BUDGET_MS.get();
        int configWorkers = com.epicskydex.asyncengine.config.AsyncEngineConfig.MAX_WORKER_THREADS.get();
        if (configWorkers <= 0) configWorkers = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
        AdaptiveController.evaluate(hasAnomaly, tick, configBudget, configWorkers);

        if (REPORT_INTERVAL_TICKS > 0 && tick % REPORT_INTERVAL_TICKS == 0) {
            logPeriodicReport(tick);
            suspensionsThisWindow = 0;
        }
    }

    private static boolean detectActiveAnomalies() {
        return carryOverDepthSnapshot > CARRY_OVER_WARN_THRESHOLD
            || clientResyncsThisTick  > RESYNC_STORM_THRESHOLD
            || suspensionsThisWindow  > SUSPENSION_SPIKE_THRESHOLD
            || (oldestCarryOverCreatedTick != Long.MAX_VALUE
                && currentTick - oldestCarryOverCreatedTick > MAX_CARRY_OVER_AGE_TICKS);
    }

    private static void checkAnomalies(long tick) {
        if (carryOverDepthSnapshot > CARRY_OVER_WARN_THRESHOLD) {
            Asyncengine.LOGGER.warn(
                "[AsyncEngine] CARRY-OVER DRIFT: queue depth {} > threshold {}. " +
                "Flush budget too small or explosion cascade. " +
                "-> Check FLUSH_BUDGET_MS and CARRY_OVER_MAX_PER_TICK.",
                carryOverDepthSnapshot, CARRY_OVER_WARN_THRESHOLD
            );
        }

        if (clientResyncsThisTick > RESYNC_STORM_THRESHOLD) {
            Asyncengine.LOGGER.warn(
                "[AsyncEngine] RESYNC STORM: {} client resyncs in one tick (threshold: {}). " +
                "Players may see flickering blocks. " +
                "-> Increase flush budget or disable async explosions.",
                clientResyncsThisTick, RESYNC_STORM_THRESHOLD
            );
        }

        if (suspensionsThisWindow > SUSPENSION_SPIKE_THRESHOLD && tick % 10 == 0) {
            Asyncengine.LOGGER.warn(
                "[AsyncEngine] SUSPENSION SPIKE: {} new entity suspensions in the last {} ticks. " +
                "Possible state corruption. " +
                "-> Add affected entity classes to the synchronized list.",
                suspensionsThisWindow, Math.min(tick, 100)
            );
        }

        if (oldestCarryOverCreatedTick != Long.MAX_VALUE) {
            long age = tick - oldestCarryOverCreatedTick;
            if (age > MAX_CARRY_OVER_AGE_TICKS) {
                Asyncengine.LOGGER.warn(
                    "[AsyncEngine] CARRY-OVER STALE: oldest entry is {} ticks old (max: {}). " +
                    "Block updates are severely delayed. " +
                    "-> Increase FLUSH_BUDGET_MS or check CARRY_OVER_MAX_PER_TICK.",
                    age, MAX_CARRY_OVER_AGE_TICKS
                );
            }
        }

        if (tick > 200 && regionCountLastTick == 1 && totalEntitiesTicked > 50 && tick % 200 == 0) {
            Asyncengine.LOGGER.warn(
                "[AsyncEngine] SINGLE REGION: all {} entities in one region, no real parallelism. " +
                "-> Decrease REGION_MERGE_THRESHOLD or check player clustering.",
                totalEntitiesTicked
            );
        }
    }

    private static void logPeriodicReport(long tick) {
        long   avgFlushNs  = flushCount.get() > 0 ? flushDurationNsTotal.get() / flushCount.get() : 0;
        double avgFlushMs  = avgFlushNs / 1_000_000.0;
        double maxFlushMs  = flushDurationNsMax / 1_000_000.0;
        double lastFlushMs = flushDurationNsLast / 1_000_000.0;

        long[] sortedFlush = Arrays.copyOf(flushDurationsWindow, WINDOW);
        Arrays.sort(sortedFlush);
        double p95FlushMs = sortedFlush[(int)(WINDOW * 0.95)] / 1_000_000.0;

        int carryOverTrend = 0;
        for (int i = 1; i < Math.min((int)(tick % WINDOW), WINDOW); i++) {
            if      (carryOverDepthWindow[i] > carryOverDepthWindow[i - 1]) carryOverTrend++;
            else if (carryOverDepthWindow[i] < carryOverDepthWindow[i - 1]) carryOverTrend--;
        }
        String trend  = carryOverTrend > 10 ? "RISING (!)" : carryOverTrend < -10 ? "falling" : "stable";
        String oldest = oldestCarryOverCreatedTick == Long.MAX_VALUE
                      ? "none" : (tick - oldestCarryOverCreatedTick) + "T";

        Asyncengine.LOGGER.debug(
            "\n[AsyncEngine|Telemetry] == Tick {} Report ==\n" +
            "  FLUSH:      avg={}ms  p95={}ms  max={}ms  last={}ms\n" +
            "  CARRY-OVER: depth={}  trend={}  oldest={}\n" +
            "  ENTITIES:   ticked={}  suspended={}  new/window={}\n" +
            "  REGIONS:    {}  resyncs/tick~={}\n" +
            "  BUFFER:     entries@flush={}\n" +
            "  STATUS:     {}",
            tick,
            String.format("%.2f", avgFlushMs),  String.format("%.2f", p95FlushMs),
            String.format("%.2f", maxFlushMs),   String.format("%.2f", lastFlushMs),
            carryOverDepthSnapshot, trend, oldest,
            totalEntitiesTicked, SuspendedEntityRegistry.count(), suspensionsThisWindow,
            regionCountLastTick, resyncCountWindow[(int)(tick % WINDOW)],
            bufferEntriesAtFlush,
            deriveHealthStatus()
        );

        flushDurationNsTotal.set(0);
        flushCount.set(0);
        flushDurationNsMax = 0;
    }

    private static String deriveHealthStatus() {
        List<String> issues = new ArrayList<>();
        if (carryOverDepthSnapshot > CARRY_OVER_WARN_THRESHOLD)   issues.add("CARRY-OVER-DRIFT");
        if (clientResyncsThisTick  > RESYNC_STORM_THRESHOLD)      issues.add("RESYNC-STORM");
        if (suspensionsThisWindow  > SUSPENSION_SPIKE_THRESHOLD)  issues.add("SUSPENSION-SPIKE");
        if (regionCountLastTick == 1 && totalEntitiesTicked > 50) issues.add("NO-PARALLELISM");
        if (oldestCarryOverCreatedTick != Long.MAX_VALUE &&
            currentTick - oldestCarryOverCreatedTick > MAX_CARRY_OVER_AGE_TICKS) issues.add("CARRY-OVER-STALE");
        return issues.isEmpty() ? "HEALTHY" : "WARN: " + String.join(", ", issues);
    }

    public static void reset() {
        flushDurationNsTotal.set(0);
        flushCount.set(0);
        flushDurationNsMax     = 0;
        carryOverDepthSnapshot = 0;
        clientResyncsThisTick  = 0;
        regionCountLastTick    = 0;
        totalEntitiesTicked    = 0;
        suspensionsThisWindow  = 0;
        lastSuspensionCount    = 0;
        oldestCarryOverCreatedTick = Long.MAX_VALUE;
        Arrays.fill(flushDurationsWindow, 0);
        Arrays.fill(carryOverDepthWindow,  0);
        Arrays.fill(resyncCountWindow,     0);
    }
}

