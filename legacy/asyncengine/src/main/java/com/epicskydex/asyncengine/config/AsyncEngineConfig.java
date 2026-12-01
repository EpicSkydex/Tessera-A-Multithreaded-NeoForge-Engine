package com.epicskydex.asyncengine.config;

import net.neoforged.neoforge.common.ModConfigSpec;

public class AsyncEngineConfig {

    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.BooleanValue ASYNC_ENTITIES_ENABLED;
    public static final ModConfigSpec.BooleanValue ASYNC_BLOCK_ENTITIES_ENABLED;
    public static final ModConfigSpec.BooleanValue ASYNC_EXPLOSIONS_ENABLED;
    public static final ModConfigSpec.IntValue MAX_WORKER_THREADS;

    public static final ModConfigSpec.IntValue WARMUP_TICKS;
    public static final ModConfigSpec.BooleanValue PER_TYPE_WARMUP;
    public static final ModConfigSpec.ConfigValue<java.util.List<? extends String>> WARMUP_CLASSES;

    public static final ModConfigSpec.IntValue REGION_MERGE_THRESHOLD;

    public static final ModConfigSpec.BooleanValue BUFFER_BLOCK_UPDATES;
    public static final ModConfigSpec.BooleanValue BUFFER_ENTITY_SPAWNS;
    public static final ModConfigSpec.BooleanValue BUFFER_NEIGHBOR_UPDATES;

    public static final ModConfigSpec.IntValue FLUSH_BUDGET_MS;

    public static final ModConfigSpec.IntValue CARRY_OVER_MAX_PER_TICK;

    public static final ModConfigSpec.BooleanValue LOG_FLUSH_METRICS;

    public static final ModConfigSpec.BooleanValue WARN_FLUSH_BUDGET_EXCEEDED;

    public static final ModConfigSpec.IntValue READ_CACHE_SIZE_PER_WORKER;

    public static final ModConfigSpec.BooleanValue SKIP_FOREIGN_ASYNC_THREADS;
    public static final ModConfigSpec.ConfigValue<java.util.List<? extends String>> KNOWN_ASYNC_THREAD_PREFIXES;

    public static final ModConfigSpec.BooleanValue LOG_SUSPENDED_ENTITIES;
    public static final ModConfigSpec.BooleanValue FALLBACK_TO_SYNC_ON_ERROR;
    public static final ModConfigSpec.ConfigValue<java.util.List<? extends String>> SYNCHRONIZED_ENTITIES;

    public static final ModConfigSpec.BooleanValue DEFER_INSIDE_EFFECTS;
    public static final ModConfigSpec.ConfigValue<java.util.List<? extends String>> INSIDE_DEFER_NAMESPACES;
    public static final ModConfigSpec.BooleanValue KINETIC_NETWORK_AFFINITY;
    public static final ModConfigSpec.BooleanValue FORCE_CONCURRENT_KINETIC_MAPS;

    public static final ModConfigSpec.BooleanValue POI_THREAD_GUARD;

    public static final ModConfigSpec.IntValue CROWD_REGION_THRESHOLD;
    public static final ModConfigSpec.BooleanValue SPECULATIVE_PATH_PRECOMPUTE;
    public static final ModConfigSpec.IntValue PRECOMPUTE_MAX_PER_TICK;

    public static final ModConfigSpec SPEC;

    static {
        BUILDER.push("threading");
        ASYNC_ENTITIES_ENABLED = BUILDER
                .comment("Asynchronous entity ticking via spatial graph partitioning.")
                .define("asyncEntitiesEnabled", true);
        ASYNC_BLOCK_ENTITIES_ENABLED = BUILDER
                .comment("Asynchronous block entity ticking. Disabled: can deadlock with C2ME chunk loads.")
                .define("asyncBlockEntitiesEnabled", false);
        ASYNC_EXPLOSIONS_ENABLED = BUILDER
                .comment("Asynchronous explosion computation. Worker-thread explosions only.")
                .define("asyncExplosionsEnabled", false);
        MAX_WORKER_THREADS = BUILDER
                .comment("Number of async worker threads. 0 = auto-detect (recommended). Manual override: set to a positive value. Auto formula: max(1, logicalCores - 1), no cap.")
                .defineInRange("maxWorkerThreads", 0, 0, 256);
        BUILDER.pop();

        BUILDER.push("warmup");
        WARMUP_TICKS = BUILDER
                .comment(
                        "Tick the world fully synchronously for this many ticks after server start.",
                        "Lets chunk/contraption classes load on the main thread before async begins,",
                        "avoiding the classloader/Mixin deadlock during the initial load storm.",
                        "0 = disabled."
                )
                .defineInRange("warmupTicks", 1200, 0, 72000);
        PER_TYPE_WARMUP = BUILDER
                .comment(
                        "Tick each entity type synchronously the first time it is ever seen,",
                        "so its classes are loaded on the main thread instead of on a worker."
                )
                .define("perTypeWarmup", true);
        WARMUP_CLASSES = BUILDER
                .comment(
                        "Classes force-loaded on the main thread at server start so their Mixin",
                        "transformation never happens on a worker thread (deadlock source).",
                        "Missing classes are skipped silently. Add your own hot classes here."
                )
                .defineListAllowEmpty("warmupClasses", java.util.List.of(
                        "net.minecraft.world.level.pathfinder.PathfindingContext",
                        "net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhaseManager",
                        "com.simibubi.create.content.equipment.toolbox.ToolboxHandler",
                        "com.simibubi.create.content.kinetics.fan.processing.FanProcessing",
                        "com.simibubi.create.content.kinetics.RotationPropagator",
                        "com.simibubi.create.foundation.utility.BlockHelper",
                        "com.simibubi.create.content.contraptions.ContraptionCollider"
                ), o -> o instanceof String);
        BUILDER.pop();

        BUILDER.push("regions");
        REGION_MERGE_THRESHOLD = BUILDER
                .comment("Chebyshev chunk distance for region merging.")
                .defineInRange("regionMergeThreshold", 2, 1, 16);
        BUILDER.pop();

        BUILDER.push("doubleBuffer");
        BUFFER_BLOCK_UPDATES = BUILDER
                .define("bufferBlockUpdates", true);
        BUFFER_ENTITY_SPAWNS = BUILDER
                .define("bufferEntitySpawns", true);
        BUFFER_NEIGHBOR_UPDATES = BUILDER
                .define("bufferNeighborUpdates", true);
        BUILDER.pop();

        BUILDER.push("flushBudget");
        FLUSH_BUDGET_MS = BUILDER
                .comment(
                        "Maximale Flush-Dauer pro Tick in Millisekunden.",
                        "Excess -> carry-over queue (next tick).",
                        "0 = no limit. Recommended: 10-12ms at 20 TPS."
                )
                .defineInRange("flushBudgetMs", 12, 0, 50);
        CARRY_OVER_MAX_PER_TICK = BUILDER
                .comment("Max. Carry-Over-Eintraege die pro Tick vorgezogen werden. 0 = alle.")
                .defineInRange("carryOverMaxPerTick", 1000, 0, 10000);
        LOG_FLUSH_METRICS = BUILDER
                .comment("Flush-Metriken loggen (DEBUG). Nur fuer Benchmarking.")
                .define("logFlushMetrics", false);
        WARN_FLUSH_BUDGET_EXCEEDED = BUILDER
                .comment("Warn when the flush budget is exceeded.")
                .define("warnFlushBudgetExceeded", true);
        BUILDER.pop();

        BUILDER.push("readCache");
        READ_CACHE_SIZE_PER_WORKER = BUILDER
                .comment(
                        "ThreadLocal read-cache size per worker thread.",
                        "Reduziert ConcurrentHashMap-Memory-Barriers (Gemini-Concern).",
                        "0 = no cache. Recommended: 8-16."
                )
                .defineInRange("readCacheSizePerWorker", 8, 0, 64);
        BUILDER.pop();

        BUILDER.push("compatibility");
        SKIP_FOREIGN_ASYNC_THREADS = BUILDER
                .define("skipForeignAsyncThreads", true);
        KNOWN_ASYNC_THREAD_PREFIXES = BUILDER
                .defineListAllowEmpty(
                        "knownAsyncThreadPrefixes",
                        java.util.List.of("C2ME", "c2me", "Async", "HMT", "hari", "ServerWorker"),
                        o -> o instanceof String
                );
        BUILDER.pop();

        BUILDER.push("errorHandling");
        LOG_SUSPENDED_ENTITIES = BUILDER.define("logSuspendedEntities", true);
        FALLBACK_TO_SYNC_ON_ERROR = BUILDER.define("fallbackToSyncOnError", true);
        BUILDER.pop();

        BUILDER.push("synchronizedEntities");
        SYNCHRONIZED_ENTITIES = BUILDER
                .comment(
                        "Entity types that are ALWAYS ticked on the main thread (never async).",
                        "Format: 'minecraft:creeper', 'create:contraption_entity', etc.",
                        "Aendere im laufenden Betrieb via: /asyncengine sync add/remove",
                        "Built-in entries (TNT, players, bosses, vehicles, projectiles) are always active regardless of this list."
                )
                .defineListAllowEmpty(
                        "synchronizedEntities",
                        java.util.List.of(
                                "create:contraption_entity",
                                "create:carriage_contraption",
                                "ars_nouveau:whirlwind",
                                "cataclysm:ignis"
                        ),
                        o -> o instanceof String
                );
        BUILDER.pop();

        BUILDER.push("createCompat");
        DEFER_INSIDE_EFFECTS = BUILDER
                .comment(
                        "Relay entityInside() of blocks from the namespaces below to the main thread",
                        "when triggered from a worker. Fixes belt/fan NPEs and keeps workers out of",
                        "KineticNetwork on the entity path. Costs <1 tick delay for those contacts."
                )
                .define("deferInsideEffects", true);
        INSIDE_DEFER_NAMESPACES = BUILDER
                .comment("Block namespaces whose entityInside runs main-thread-only. Cached per block, restart to apply changes.")
                .defineListAllowEmpty("insideDeferralNamespaces", java.util.List.of("create"), o -> o instanceof String);
        KINETIC_NETWORK_AFFINITY = BUILDER
                .comment(
                        "Group block entities sharing a Create KineticNetwork onto one region/thread.",
                        "Only takes effect once asyncBlockEntitiesEnabled is turned back on."
                )
                .define("kineticNetworkAffinity", true);
        FORCE_CONCURRENT_KINETIC_MAPS = BUILDER
                .comment(
                        "Swap KineticNetwork members/sources HashMaps for ConcurrentHashMap at construction.",
                        "Safety net against structural map corruption ONLY - the stress/speed float math",
                        "in Create stays non-atomic. Network affinity above is the actual fix; leave this",
                        "off unless the log still shows kinetic CMEs with affinity active."
                )
                .define("forceConcurrentKineticMaps", false);
        BUILDER.pop();

        BUILDER.push("poiGuard");
        POI_THREAD_GUARD = BUILDER
                .comment(
                        "Read/write lock around PoiManager (village distance tracker + POI queries).",
                        "Fixes the LongLinkedOpenHashSet ArrayIndexOutOfBounds when worker-thread",
                        "MoveThroughVillageGoal races the main-thread distance tracker updates."
                )
                .define("poiThreadGuard", true);
        BUILDER.pop();

        BUILDER.push("crowd");
        CROWD_REGION_THRESHOLD = BUILDER
                .comment(
                        "Region size from which the two-phase split kicks in: phase A precomputes",
                        "paths in parallel, phase B then executes the region sequentially as before."
                )
                .defineInRange("crowdRegionThreshold", 32, 8, 512);
        SPECULATIVE_PATH_PRECOMPUTE = BUILDER
                .comment("Precompute A* for throttled navigations in crowded regions during phase A.")
                .define("speculativePathPrecompute", true);
        PRECOMPUTE_MAX_PER_TICK = BUILDER
                .comment("Upper bound of speculative path computations per tick. 0 = unlimited.")
                .defineInRange("precomputeMaxPerTick", 64, 0, 1024);
        BUILDER.pop();

        SPEC = BUILDER.build();
    }
}