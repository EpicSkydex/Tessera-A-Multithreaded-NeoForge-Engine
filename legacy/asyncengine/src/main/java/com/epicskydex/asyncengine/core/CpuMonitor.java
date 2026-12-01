package com.epicskydex.asyncengine.core;

import com.sun.management.OperatingSystemMXBean;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public final class CpuMonitor {

    private static final int WINDOW = 60;

    private static final char BAR_FULL = '\u2588';
    private static final char BAR_EMPTY = '\u2591';
    private static final char[] SPARK = {
        ' ', '\u2581', '\u2582', '\u2583', '\u2584', '\u2585', '\u2586', '\u2587', '\u2588'
    };

    private static OperatingSystemMXBean osBean;
    private static ThreadMXBean threadBean;
    private static boolean threadCpuSupported = false;

    private static final double[] sysLoad = new double[WINDOW];
    private static final double[] procLoad = new double[WINDOW];
    private static final double[] msptRing = new double[WINDOW];
    private static int ringIndex = 0;
    private static int ringFilled = 0;

    private static final List<Thread> workers = new CopyOnWriteArrayList<>();
    private static final List<Long> workerLastCpu = new CopyOnWriteArrayList<>();
    private static final List<Double> workerUtil = new CopyOnWriteArrayList<>();
    private static long lastSampleWallNs = 0;

    private static volatile long tickStartNs = 0;
    private static volatile double lastMspt = 0;
    private static volatile double avgMspt = 0;
    private static int sampleCounter = 0;

    public static void init() {
        try {
            osBean = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        } catch (Throwable t) {
            osBean = null;
        }
        threadBean = ManagementFactory.getThreadMXBean();
        try {
            if (threadBean.isThreadCpuTimeSupported()) {
                threadBean.setThreadCpuTimeEnabled(true);
                threadCpuSupported = true;
            }
        } catch (Throwable t) {
            threadCpuSupported = false;
        }
        lastSampleWallNs = System.nanoTime();
    }

    public static void registerWorker(Thread thread) {
        workers.add(thread);
        workerLastCpu.add(0L);
        workerUtil.add(0.0);
    }

    public static void clearWorkers() {
        workers.clear();
        workerLastCpu.clear();
        workerUtil.clear();
    }

    public static void onTickStart() {
        tickStartNs = System.nanoTime();
    }

    public static void onTickEnd() {
        long durationNs = System.nanoTime() - tickStartNs;
        lastMspt = durationNs / 1_000_000.0;
        avgMspt = avgMspt == 0 ? lastMspt : avgMspt * 0.9 + lastMspt * 0.1;

        if (++sampleCounter >= 20) {
            sampleCounter = 0;
            sample();
        }
    }

    private static void sample() {
        double sys = osBean != null ? osBean.getCpuLoad() : -1;
        double proc = osBean != null ? osBean.getProcessCpuLoad() : -1;
        sysLoad[ringIndex] = sys < 0 ? 0 : sys;
        procLoad[ringIndex] = proc < 0 ? 0 : proc;
        msptRing[ringIndex] = Math.min(lastMspt, 50.0) / 50.0;
        ringIndex = (ringIndex + 1) % WINDOW;
        if (ringFilled < WINDOW) ringFilled++;

        long nowWall = System.nanoTime();
        long wallDelta = nowWall - lastSampleWallNs;
        if (threadCpuSupported && wallDelta > 0) {
            // registerWorker() appends to the three lists non-atomically from pool threads
            // as workers spawn, while this runs on main. Bound the loop by the smallest list
            // so a half-finished registration can never trip an IndexOutOfBounds here.
            int n = Math.min(workers.size(), Math.min(workerLastCpu.size(), workerUtil.size()));
            for (int i = 0; i < n; i++) {
                Thread t = workers.get(i);
                if (t == null || !t.isAlive()) {
                    workerUtil.set(i, 0.0);
                    continue;
                }
                long cpu = threadBean.getThreadCpuTime(t.threadId());
                if (cpu < 0) {
                    workerUtil.set(i, 0.0);
                    continue;
                }
                long last = workerLastCpu.get(i);
                double util = last > 0 ? (cpu - last) / (double) wallDelta : 0;
                workerUtil.set(i, clamp01(util));
                workerLastCpu.set(i, cpu);
            }
        }
        lastSampleWallNs = nowWall;
    }

    public static String statusPanel(int logicalCores, int workerCount, String state, String stateColor,
                                     int regions, int asyncEntities, int suspended, int syncTypes,
                                     boolean forceSync) {
        StringBuilder sb = new StringBuilder();

        double sysNow = latest(sysLoad);
        double procNow = latest(procLoad);
        double tps = lastMspt <= 50 ? 20.0 : 1000.0 / lastMspt;

        sb.append("\u00a78\u2550\u2550 \u00a76AsyncEngine \u00a78\u2014 \u00a7eLive Monitor \u00a78\u2550\u2550\u00a7r\n");

        long totalMem = osBean != null ? safeTotalMem() : 0;
        long usedHeap = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        long maxHeap = Runtime.getRuntime().maxMemory();

        sb.append("\u00a77CPU:\u00a7r ").append(CpuInfo.model()).append("\n");
        sb.append("\u00a78     ").append(CpuInfo.topologyString())
          .append("   \u00a77Workers:\u00a7r ").append(workerCount)
          .append("   \u00a77State:\u00a7r ").append(stateColor).append(state).append("\u00a7r");
        if (forceSync) sb.append(" \u00a7c(FORCED SYNC)\u00a7r");
        sb.append("\n");

        sb.append("\u00a77System CPU:\u00a7r ").append(bar(sysNow, 14)).append(" ")
          .append(pct(sysNow)).append("  \u00a78").append(sparkline(sysLoad)).append("\u00a7r\n");
        sb.append("\u00a77Server JVM:\u00a7r ").append(bar(procNow, 14)).append(" ")
          .append(pct(procNow)).append("  \u00a78").append(sparkline(procLoad)).append("\u00a7r\n");

        sb.append("\u00a77MSPT:\u00a7r ").append(String.format("%.1f", lastMspt)).append("ms")
          .append("  \u00a77avg:\u00a7r ").append(String.format("%.1f", avgMspt)).append("ms")
          .append("  \u00a77TPS:\u00a7r ").append(tpsColor(tps)).append(String.format("%.1f", tps)).append("\u00a7r")
          .append("  \u00a78").append(sparkline(msptRing)).append("\u00a7r\n");

        if (maxHeap > 0) {
            double heapFrac = (double) usedHeap / maxHeap;
            sb.append("\u00a77Heap:\u00a7r ").append(bar(heapFrac, 14)).append(" ")
              .append(usedHeap / (1024 * 1024)).append("/").append(maxHeap / (1024 * 1024)).append(" MB");
            if (totalMem > 0) sb.append("  \u00a77RAM:\u00a7r ").append(totalMem / (1024 * 1024)).append(" MB");
            sb.append("\n");
        }

        sb.append("\u00a77Regions:\u00a7r ").append(regions)
          .append("   \u00a77Async entities:\u00a7r ").append(asyncEntities)
          .append("   \u00a77Suspended:\u00a7r ").append(suspended)
          .append("   \u00a77Sync types:\u00a7r ").append(syncTypes).append("\n");

        sb.append("\u00a76Worker threads\u00a7r\n");
        if (!threadCpuSupported) {
            sb.append("\u00a78  per-thread CPU timing not supported by this JVM\u00a7r\n");
        } else if (workers.isEmpty()) {
            sb.append("\u00a78  no worker threads spawned yet\u00a7r\n");
        } else {
            int shown = Math.min(workers.size(), 24);
            for (int i = 0; i < shown; i++) {
                double u = i < workerUtil.size() ? workerUtil.get(i) : 0;
                sb.append("\u00a77 #").append(String.format("%-2d", i)).append("\u00a7r ")
                  .append(bar(u, 10)).append(" ").append(pct(u)).append("\n");
            }
            if (workers.size() > shown) {
                sb.append("\u00a78  ... ").append(workers.size() - shown).append(" more\u00a7r\n");
            }
        }

        return sb.toString();
    }

    private static long safeTotalMem() {
        try {
            return osBean.getTotalMemorySize();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String bar(double frac, int width) {
        frac = clamp01(frac);
        int n = (int) Math.round(frac * width);
        StringBuilder sb = new StringBuilder();
        sb.append(utilColor(frac));
        for (int i = 0; i < n; i++) sb.append(BAR_FULL);
        sb.append("\u00a78");
        for (int i = n; i < width; i++) sb.append(BAR_EMPTY);
        sb.append("\u00a7r");
        return sb.toString();
    }

    private static String sparkline(double[] ring) {
        StringBuilder sb = new StringBuilder();
        int count = ringFilled;
        int start = (ringIndex - count + WINDOW) % WINDOW;
        for (int i = 0; i < count; i++) {
            double v = clamp01(ring[(start + i) % WINDOW]);
            int level = (int) Math.round(v * (SPARK.length - 1));
            if (level < 0) level = 0;
            if (level >= SPARK.length) level = SPARK.length - 1;
            sb.append(SPARK[level]);
        }
        return sb.toString();
    }

    private static String pct(double frac) {
        return utilColor(frac) + String.format("%3d%%", (int) Math.round(clamp01(frac) * 100)) + "\u00a7r";
    }

    private static String utilColor(double frac) {
        if (frac >= 0.8) return "\u00a7c";
        if (frac >= 0.5) return "\u00a7e";
        return "\u00a7a";
    }

    private static String tpsColor(double tps) {
        if (tps >= 19.5) return "\u00a7a";
        if (tps >= 15.0) return "\u00a7e";
        return "\u00a7c";
    }

    private static double latest(double[] ring) {
        if (ringFilled == 0) return 0;
        int last = (ringIndex - 1 + WINDOW) % WINDOW;
        return ring[last];
    }

    private static double clamp01(double v) {
        if (v < 0) return 0;
        if (v > 1) return 1;
        return v;
    }

    public static double lastMspt() { return lastMspt; }
    public static double avgMspt() { return avgMspt; }

    public static void reset() {
        ringIndex = 0;
        ringFilled = 0;
        sampleCounter = 0;
        lastMspt = 0;
        avgMspt = 0;
        for (int i = 0; i < WINDOW; i++) {
            sysLoad[i] = 0;
            procLoad[i] = 0;
            msptRing[i] = 0;
        }
    }

    private CpuMonitor() {}
}

