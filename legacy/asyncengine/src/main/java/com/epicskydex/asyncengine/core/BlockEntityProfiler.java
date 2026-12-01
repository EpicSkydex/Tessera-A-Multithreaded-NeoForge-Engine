package com.epicskydex.asyncengine.core;

import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class BlockEntityProfiler {

    private static volatile boolean enabled = false;
    private static volatile long startNanos = 0L;

    private static final Map<String, long[]> STATS = new ConcurrentHashMap<>();

    private static final ThreadLocal<java.util.ArrayDeque<Long>> STARTS =
        ThreadLocal.withInitial(java.util.ArrayDeque::new);

    public static void begin() {
        STARTS.get().push(System.nanoTime());
    }

    public static void end(String type, net.minecraft.core.BlockPos pos) {
        Long start = STARTS.get().poll();
        if (start == null) return;
        record(type, pos, System.nanoTime() - start);
    }

    private static volatile String worstType = "-";
    private static volatile long worstPos = 0L;
    private static volatile long worstNanos = 0L;

    public static boolean isEnabled() {
        return enabled;
    }

    public static void enable() {
        STATS.clear();
        worstType = "-";
        worstPos = 0L;
        worstNanos = 0L;
        startNanos = System.nanoTime();
        enabled = true;
    }

    public static void disable() {
        enabled = false;
    }

    public static void record(String type, BlockPos pos, long nanos) {
        long[] s = STATS.computeIfAbsent(type, k -> new long[2]);
        synchronized (s) {
            s[0]++;
            s[1] += nanos;
        }
        if (nanos > worstNanos) {
            worstNanos = nanos;
            worstType = type;
            worstPos = pos.asLong();
        }
    }

    public static String report(int limit) {
        if (startNanos == 0L) {
            return "\u00a7e[AsyncEngine] No profiling data. Run \u00a7f/asyncengine profile on\u00a7e during lag first.";
        }

        double sampleMs = (System.nanoTime() - startNanos) / 1_000_000.0;
        double sampleSec = Math.max(0.001, sampleMs / 1000.0);

        List<Map.Entry<String, long[]>> rows = new ArrayList<>(STATS.entrySet());
        rows.sort(Comparator.comparingLong((Map.Entry<String, long[]> e) -> e.getValue()[1]).reversed());

        StringBuilder sb = new StringBuilder();
        sb.append("\u00a76=== AsyncEngine Block-Entity Hotspots ===\u00a7r\n");
        sb.append(String.format("\u00a77Sample: %.1fs  |  tracked types: %d\u00a7r\n", sampleSec, rows.size()));
        sb.append("\u00a78type \u00a77| \u00a78count \u00a77| \u00a78ms/s \u00a77| \u00a78avg \u00b5s\u00a7r\n");

        int shown = 0;
        for (Map.Entry<String, long[]> e : rows) {
            if (shown >= limit) break;
            long count = e.getValue()[0];
            long totalNanos = e.getValue()[1];
            double msPerSec = (totalNanos / 1_000_000.0) / sampleSec;
            double avgMicros = count == 0 ? 0 : (totalNanos / 1000.0) / count;
            String color = msPerSec > 10 ? "\u00a7c" : msPerSec > 3 ? "\u00a7e" : "\u00a7a";
            sb.append(String.format("%s%-34s \u00a77%6d  %s%6.2f\u00a77  %7.1f\u00a7r\n",
                color, trim(e.getKey()), count, color, msPerSec, avgMicros));
            shown++;
        }

        if (worstNanos > 0) {
            BlockPos p = BlockPos.of(worstPos);
            sb.append(String.format(
                "\u00a76Worst single tick: \u00a7f%s \u00a77@ \u00a7f%d %d %d \u00a77(%.2f ms)\u00a7r",
                trim(worstType), p.getX(), p.getY(), p.getZ(), worstNanos / 1_000_000.0));
        }
        return sb.toString();
    }

    private static String trim(String s) {
        if (s == null) return "?";
        return s.length() > 34 ? s.substring(s.length() - 34) : s;
    }

    private BlockEntityProfiler() {}
}
