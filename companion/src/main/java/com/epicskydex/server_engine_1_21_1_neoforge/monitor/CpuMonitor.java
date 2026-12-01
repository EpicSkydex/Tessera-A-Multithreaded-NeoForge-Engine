package com.epicskydex.server_engine_1_21_1_neoforge.monitor;

import com.sun.management.OperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.MinecraftServer;

/**
 * The live monitor: CPU, JVM, tick timing and the engine's own counters, drawn as text.
 *
 * <h2>What was kept from the proof-of-concept, and what could not be</h2>
 * The layout is the one from the predecessor mod, deliberately — the bars, the sparklines, the
 * ring buffers, the per-worker breakdown. What changed is where the numbers come from. The old
 * panel's engine section reported an adaptive circuit-breaker state, a suspended-entity count and a
 * synchronised-type registry; this architecture has none of those, by decision, because they belong
 * to the design it replaced. Those lines now carry what this engine actually measures: regions,
 * barriers, owned chunk reads, transfers and ownership violations. Same window, real numbers.
 *
 * <h2>Worker discovery</h2>
 * Workers are found by thread name rather than by being handed to {@link #registerWorker(Thread)},
 * so the monitor needs no call sites inside the engine and cannot drift out of date when the pool
 * is restarted. {@code registerWorker} still exists for anything that wants to declare a thread
 * explicitly; both feed the same table.
 *
 * <h2>Threading</h2>
 * {@link #onTickEnd()} samples on the server thread and the command renders on the server thread,
 * so the ring buffers need no synchronisation. The per-worker table is a concurrent map because
 * discovery reads thread ids that appear and disappear underneath it.
 */
public final class CpuMonitor {
    /** Samples retained for the sparklines. One sample per second, so this is the last minute. */
    private static final int WINDOW = 60;

    /** Thread name prefix the engine gives its region workers. */
    private static final String WORKER_PREFIX = "tessera-region-";

    private static final char BAR_FULL = '█';
    private static final char BAR_EMPTY = '░';
    private static final char[] SPARK = {
        ' ', '▁', '▂', '▃', '▄', '▅', '▆', '▇', '█'
    };

    private static OperatingSystemMXBean osBean;
    private static ThreadMXBean threadBean;
    private static boolean threadCpuSupported;
    private static volatile boolean initialised;

    private static final double[] sysLoad = new double[WINDOW];
    private static final double[] procLoad = new double[WINDOW];
    private static final double[] msptRing = new double[WINDOW];
    private static int ringIndex = 0;
    private static int ringFilled = 0;

    /** Per-worker CPU accounting, keyed by thread id so a dead worker can simply disappear. */
    private static final Map<Long, Worker> workers = new ConcurrentHashMap<>();

    private static long lastSampleWallNs = 0;

    private static volatile long tickStartNs = 0;
    private static volatile double lastMspt = 0;
    private static volatile double avgMspt = 0;
    private static int sampleCounter = 0;

    private CpuMonitor() {}

    private static final class Worker {
        final String name;
        long lastCpuNs;
        double utilisation;

        Worker(String name) {
            this.name = name;
        }
    }

    /**
     * Binds the management beans. Safe to call more than once.
     * <p>
     * Both beans are optional in principle: {@code com.sun.management.OperatingSystemMXBean} is a
     * HotSpot extension and per-thread CPU timing is not required of a JVM. Where either is
     * missing the panel says so instead of drawing an empty bar, because an empty bar and a bar
     * reading zero look identical and mean opposite things.
     */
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
        initialised = true;
    }

    /** {@return whether {@link #init()} has run} */
    public static boolean initialised() {
        return initialised;
    }

    /**
     * Declares a thread as a region worker explicitly.
     * <p>
     * Not needed for threads the engine names {@code tessera-region-N} — those are discovered
     * on their own. This exists for a pool that names its threads something else.
     */
    public static void registerWorker(Thread thread) {
        if (thread != null) {
            workers.computeIfAbsent(thread.threadId(), id -> new Worker(thread.getName()));
        }
    }

    /** Drops the worker table, for a pool restart. */
    public static void clearWorkers() {
        workers.clear();
    }

    /** Marks the start of a server tick. */
    public static void onTickStart() {
        tickStartNs = System.nanoTime();
    }

    /** Marks the end of a server tick and, once a second, takes a sample. */
    public static void onTickEnd() {
        if (tickStartNs == 0) {
            return;
        }

        long durationNs = System.nanoTime() - tickStartNs;
        lastMspt = durationNs / 1_000_000.0;
        // Exponential moving average with the proof-of-concept's coefficients: at 20 ticks per
        // second this settles over roughly half a second, which is slow enough to read and fast
        // enough to show a spike while it is happening.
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
        if (ringFilled < WINDOW) {
            ringFilled++;
        }

        long nowWall = System.nanoTime();
        long wallDelta = nowWall - lastSampleWallNs;
        if (threadCpuSupported && wallDelta > 0) {
            discoverWorkers();
            sampleWorkers(wallDelta);
        }
        lastSampleWallNs = nowWall;
    }

    /**
     * Adds region workers that have appeared and forgets those that have died.
     * <p>
     * Thread ids rather than {@link Thread} references: holding a reference to a dead worker keeps
     * it from being collected, and the id is all {@link ThreadMXBean} needs.
     */
    private static void discoverWorkers() {
        long[] ids;
        try {
            ids = threadBean.getAllThreadIds();
        } catch (Throwable t) {
            return;
        }

        java.util.Set<Long> live = new java.util.HashSet<>();
        for (long id : ids) {
            var info = threadBean.getThreadInfo(id, 0);
            if (info == null) {
                continue;
            }
            String name = info.getThreadName();
            if (name != null && name.startsWith(WORKER_PREFIX)) {
                live.add(id);
                workers.computeIfAbsent(id, key -> new Worker(name));
            }
        }

        // Explicitly registered threads outside the naming convention are kept; only discovered
        // ones are pruned, so registerWorker() does not lose its entry on the next sample.
        workers.entrySet().removeIf(entry ->
                entry.getValue().name.startsWith(WORKER_PREFIX) && !live.contains(entry.getKey()));
    }

    private static void sampleWorkers(long wallDeltaNs) {
        for (Map.Entry<Long, Worker> entry : workers.entrySet()) {
            Worker worker = entry.getValue();
            long cpu;
            try {
                cpu = threadBean.getThreadCpuTime(entry.getKey());
            } catch (Throwable t) {
                cpu = -1;
            }

            if (cpu < 0) {
                // Negative means the thread is gone or timing was switched off for it. Zero is the
                // honest reading for "not running", and the entry is dropped on the next discovery.
                worker.utilisation = 0;
                continue;
            }

            worker.utilisation = worker.lastCpuNs > 0 ? clamp01((cpu - worker.lastCpuNs) / (double) wallDeltaNs) : 0;
            worker.lastCpuNs = cpu;
        }
    }

    // --- rendering -----------------------------------------------------------------------------

    /**
     * Renders the live monitor.
     *
     * @param server the running server, for the partition and entity counts; may be {@code null}
     *               when the panel is asked for before a world exists
     */
    public static String statusPanel(MinecraftServer server) {
        StringBuilder sb = new StringBuilder();

        double sysNow = latest(sysLoad);
        double procNow = latest(procLoad);
        double tps = lastMspt <= 50 ? 20.0 : 1000.0 / lastMspt;

        sb.append("§8══ §b[§6Tessera Live Monitor§b] §8══§r\n");
        sb.append("§8   by EpicSkydex§r\n");

        long totalMem = safeTotalMem();
        long usedHeap = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        long maxHeap = Runtime.getRuntime().maxMemory();

        sb.append("§7CPU:§r ").append(CpuInfo.model()).append('\n');
        sb.append("§8 ").append(CpuInfo.topologyString())
                .append(" §7Workers:§r ").append(EngineTelemetry.workerCount())
                .append(" §7Policy:§r ").append(policyColour()).append(EngineTelemetry.policy()).append("§r")
                .append(" §7Parallel:§r ")
                .append(EngineTelemetry.parallelEnabled() ? "§aon§r" : "§eoff§r");
        if (!EngineTelemetry.available()) {
            sb.append(" §c(engine not present)§r");
        }
        sb.append('\n');

        if (osBean != null) {
            sb.append("§7System CPU:§r ").append(bar(sysNow, 14)).append(' ')
                    .append(pct(sysNow)).append(" §8").append(sparkline(sysLoad)).append("§r\n");
            sb.append("§7Server JVM:§r ").append(bar(procNow, 14)).append(' ')
                    .append(pct(procNow)).append(" §8").append(sparkline(procLoad)).append("§r\n");
        } else {
            sb.append("§8 CPU load is not exposed by this JVM§r\n");
        }

        sb.append("§7MSPT:§r ").append(oneDecimal(lastMspt)).append("ms")
                .append(" §7avg:§r ").append(oneDecimal(avgMspt)).append("ms")
                .append(" §7TPS:§r ").append(tpsColour(tps)).append(oneDecimal(tps)).append("§r")
                .append(" §8").append(sparkline(msptRing)).append("§r\n");

        if (maxHeap > 0) {
            double heapFraction = (double) usedHeap / maxHeap;
            sb.append("§7Heap:§r ").append(bar(heapFraction, 14)).append(' ')
                    .append(usedHeap / (1024 * 1024)).append('/').append(maxHeap / (1024 * 1024)).append(" MB");
            if (totalMem > 0) {
                sb.append(" §7RAM:§r ").append(totalMem / (1024 * 1024)).append(" MB");
            }
            sb.append('\n');
        }

        appendEngineLines(sb, server);
        appendWorkerLines(sb);
        return sb.toString();
    }

    /**
     * The four engine lines. Every figure is a counter the engine keeps; where one could not be
     * read it prints {@code n/a} rather than a zero that would read as good news.
     */
    private static void appendEngineLines(StringBuilder sb, MinecraftServer server) {
        sb.append("§7Regions:§r ").append(number(EngineTelemetry.totalRegions(server)))
                .append(" §7Entities:§r ").append(EngineTelemetry.totalEntities(server))
                .append(" §7Region ticks:§r ").append(number(EngineTelemetry.regionTicks()))
                .append(" §7Unowned:§r ").append(zeroIsGood(EngineTelemetry.unownedTicks()))
                .append(" §7Placeless:§r ").append(number(EngineTelemetry.positionlessTickerTicks()))
                .append('\n');

        long barriers = EngineTelemetry.barriers();
        sb.append("§7Barriers:§r ").append(barrierColour(barriers)).append(number(barriers)).append("§r")
                .append(" over ").append(number(EngineTelemetry.regionTasks())).append(" task(s)")
                .append(" §7Owned reads:§r ").append(number(EngineTelemetry.ownedChunkReads()))
                // Owned reads that still had to load the chunk, and therefore blocked. The engine has
                // kept this since the beginning and no panel showed it, which left the flying-segment
                // spikes with no candidate explanation on screen: a block-entity phase peaking at
                // 135 ms while its median stayed at 128 us is not an expensive block entity, it is a
                // thread waiting for ground. Read against Owned reads, never alone.
                .append(" §7Misses:§r ").append(number(EngineTelemetry.ownedChunkMisses()))
                .append(" §7Foreign:§r ").append(number(EngineTelemetry.foreignChunkReads()))
                // Pumped tasks with the share of barrier wall time they took, because the count
                // alone cannot say whether the barrier was working or waiting. 3 831 pumped tasks
                // was the whole of what was known about a `parallelism` of 0.61, and it was not
                // enough to tell "dispatch costs more than it saves" from "the server thread spent
                // the tick loading the workers' chunks". Never show one without the other.
                .append(" §7Pumped:§r ").append(number(EngineTelemetry.pumpedTasks()))
                .append(String.format(Locale.ROOT, " (%.0f%% of barrier)", EngineTelemetry.tickPumpShare() * 100.0))
                .append('\n');

        long begun = EngineTelemetry.transfersBegun();
        long completed = EngineTelemetry.transfersCompleted();
        sb.append("§7Transfers:§r ")
                .append(begun == completed ? "§a" : "§c")
                .append(number(completed)).append('/').append(number(begun)).append("§r")
                .append(" (").append(number(EngineTelemetry.transfersOnWorker())).append(" on a worker)")
                .append(" §7Violations:§r ").append(zeroIsGood(EngineTelemetry.violations()))
                .append(" §7of§r ").append(number(EngineTelemetry.checks())).append(" check(s)")
                .append('\n');

        // The level-wide pair, on its own line and never folded into the one above. The ownership
        // counters read one violation in 36 620 678 checks while the POI village graph was being
        // corrupted by two region workers, because they were pointed at block writes and this is not
        // a block write. Two questions, two numbers; a single figure covering both would have been
        // just as true and just as uninformative.
        sb.append("§7Level-wide state:§r ").append(zeroIsGood(EngineTelemetry.levelWideViolations()))
                .append(" §7of§r ").append(number(EngineTelemetry.levelWideChecks())).append(" check(s)")
                // The half that decides the repair. A violation count says the defect is real; this
                // says whether the contents are already partitioned, which is the difference between
                // sharding the container and posting every access to another region.
                .append(" §7in claim:§r ").append(number(EngineTelemetry.levelWideAccessesInClaim()))
                .append(" §7outside:§r ").append(zeroIsGood(EngineTelemetry.levelWideAccessesOutsideClaim()))
                .append(" §8(POI graph, POI section storage)§r")
                .append('\n');

        // Routed against applied, in that order and coloured as a pair, for the same reason as the
        // transfer line above it: a spawn that is posted and never delivered is a mob that silently
        // stops existing, and the routed count alone would read as success while it happened.
        long routed = EngineTelemetry.spawnsRouted();
        long applied = EngineTelemetry.spawnsApplied();
        sb.append("§7Spawns:§r ")
                .append(routed == applied ? "§a" : "§c")
                .append(number(applied)).append('/').append(number(routed)).append("§r")
                .append(" routed (").append(number(EngineTelemetry.spawnsAbandoned())).append(" abandoned)")
                .append(" §7Local:§r ").append(number(EngineTelemetry.spawnsLocal()))
                .append(" §7Unowned ground:§r ").append(number(EngineTelemetry.spawnsUnattributed()))
                // The pair that reads an ownership violation at ServerLevel.addEntity. That
                // assertion fails both when no claim is held and when the claim does not cover the
                // ground, and reports the same line either way; these two say which of the them it
                // was, and the two need different answers.
                .append(" §7No claim:§r ").append(number(EngineTelemetry.spawnsUnclaimed()))
                .append(" §7Exempt:§r ").append(number(EngineTelemetry.spawnsExempt()))
                .append(" §7Delivered:§r ").append(number(EngineTelemetry.spawnsDelivered()))
                .append(" §7Retired under:§r ").append(number(EngineTelemetry.spawnsGroundRetired()))
                .append(" §7Elsewhere:§r ").append(number(EngineTelemetry.spawnsDeliveredElsewhere()))
                .append('\n');
    }

    private static void appendWorkerLines(StringBuilder sb) {
        sb.append("§6Worker threads§r\n");
        if (!threadCpuSupported) {
            sb.append("§8 per-thread CPU timing is not supported by this JVM§r\n");
            return;
        }
        if (workers.isEmpty()) {
            sb.append("§8 no region workers running")
                    .append(EngineTelemetry.parallelEnabled()
                            ? " yet§r\n"
                            : "; parallel ticking is off (-Dneoforge.tessera.parallel=true)§r\n");
            return;
        }

        List<Worker> sorted = new ArrayList<>(workers.values());
        sorted.sort(Comparator.comparingInt(CpuMonitor::workerOrdinal).thenComparing(worker -> worker.name));

        int shown = Math.min(sorted.size(), 24);
        for (int i = 0; i < shown; i++) {
            Worker worker = sorted.get(i);
            sb.append("§7 #").append(String.format("%-2d", workerOrdinal(worker)))
                    .append("§r ").append(bar(worker.utilisation, 10)).append(' ')
                    .append(pct(worker.utilisation)).append('\n');
        }
        if (sorted.size() > shown) {
            sb.append("§8 ... ").append(sorted.size() - shown).append(" more§r\n");
        }
    }

    /** {@return the numeric suffix of a {@code tessera-region-N} thread, or a large sentinel} */
    private static int workerOrdinal(Worker worker) {
        int dash = worker.name.lastIndexOf('-');
        if (dash >= 0 && dash + 1 < worker.name.length()) {
            try {
                return Integer.parseInt(worker.name.substring(dash + 1));
            } catch (NumberFormatException ignored) {
                // A worker outside the naming convention, registered explicitly. Sorts last.
            }
        }
        return Integer.MAX_VALUE;
    }

    // --- formatting ----------------------------------------------------------------------------

    /**
     * One decimal place, always with a dot.
     * <p>
     * {@link String#format(String, Object...)} uses the default locale, so on a German-locale host
     * the panel read {@code MSPT: 0,2ms} — every other number Minecraft prints uses a dot, and a
     * figure that changes shape depending on who is running the server is a figure nobody can grep
     * a log for.
     */
    private static String oneDecimal(double value) {
        return String.format(java.util.Locale.ROOT, "%.1f", value);
    }

    private static String number(long value) {
        return value < 0 ? "n/a" : Long.toString(value);
    }

    private static String zeroIsGood(long value) {
        if (value < 0) {
            return "n/a";
        }
        return (value == 0 ? "§a" : "§c") + value + "§r";
    }

    private static String barrierColour(long barriers) {
        // Zero barriers is not a failure, but it does mean nothing about parallelism was exercised,
        // and every misread run in this project's history started with someone not noticing that.
        return barriers <= 0 ? "§e" : "§a";
    }

    private static String policyColour() {
        return switch (EngineTelemetry.policy()) {
            case "STRICT" -> "§a";
            case "LOG" -> "§e";
            case "OFF" -> "§c";
            default -> "§8";
        };
    }

    private static long safeTotalMem() {
        try {
            return osBean != null ? osBean.getTotalMemorySize() : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String bar(double fraction, int width) {
        fraction = clamp01(fraction);
        int filled = (int) Math.round(fraction * width);
        StringBuilder sb = new StringBuilder();
        sb.append(utilColour(fraction));
        sb.append(String.valueOf(BAR_FULL).repeat(filled));
        sb.append("§8");
        sb.append(String.valueOf(BAR_EMPTY).repeat(width - filled));
        sb.append("§r");
        return sb.toString();
    }

    private static String sparkline(double[] ring) {
        StringBuilder sb = new StringBuilder();
        int count = ringFilled;
        int start = (ringIndex - count + WINDOW) % WINDOW;
        for (int i = 0; i < count; i++) {
            double value = clamp01(ring[(start + i) % WINDOW]);
            int level = (int) Math.round(value * (SPARK.length - 1));
            sb.append(SPARK[Math.max(0, Math.min(SPARK.length - 1, level))]);
        }
        return sb.toString();
    }

    private static String pct(double fraction) {
        return utilColour(fraction) + String.format("%3d%%", (int) Math.round(clamp01(fraction) * 100)) + "§r";
    }

    private static String utilColour(double fraction) {
        if (fraction >= 0.8) {
            return "§c";
        }
        if (fraction >= 0.5) {
            return "§e";
        }
        return "§a";
    }

    private static String tpsColour(double tps) {
        if (tps >= 19.5) {
            return "§a";
        }
        if (tps >= 15.0) {
            return "§e";
        }
        return "§c";
    }

    private static double latest(double[] ring) {
        if (ringFilled == 0) {
            return 0;
        }
        return ring[(ringIndex - 1 + WINDOW) % WINDOW];
    }

    private static double clamp01(double value) {
        if (value < 0) {
            return 0;
        }
        return Math.min(value, 1);
    }

    /** {@return the most recent tick's duration in milliseconds} */
    public static double lastMspt() {
        return lastMspt;
    }

    /** {@return the smoothed tick duration in milliseconds} */
    public static double avgMspt() {
        return avgMspt;
    }

    /** Clears the sampled history, for a new world or a new measurement. */
    public static void reset() {
        ringIndex = 0;
        ringFilled = 0;
        sampleCounter = 0;
        lastMspt = 0;
        avgMspt = 0;
        tickStartNs = 0;
        java.util.Arrays.fill(sysLoad, 0);
        java.util.Arrays.fill(procLoad, 0);
        java.util.Arrays.fill(msptRing, 0);
    }
}
