package com.epicskydex.server_engine_1_21_1_neoforge.guard;

import java.util.List;

/**
 * One engine call site that must survive mixin application, expressed as a bytecode fact.
 * <p>
 * Each entry says: inside a method named {@code methodName} on {@code owner}, there must be an
 * instruction that invokes {@code requiredName} on {@code requiredOwner}. That is a statement about
 * the compiled class, not about the source, which is the point — the source is in
 * {@code patches/} and is not what runs.
 *
 * <h2>Why match on method name and not descriptor</h2>
 * A descriptor is the more precise key and it is the wrong one here. It would have to be written
 * out by hand for every entry, it changes when Mojang changes a parameter type, and when it stops
 * matching the verifier reports "call site missing" — a false alarm that looks exactly like the
 * true alarm it exists to raise. A verifier whose failures cannot be told apart from its successes
 * is worse than none. Name matching over-approximates instead: if any overload named
 * {@code getChunk} still carries the call, the patch is intact, and that is the question being
 * asked.
 *
 * @param owner        internal name of the class carrying the call site
 * @param methodName   the method the call must appear in; every overload with this name is examined
 *                     and one match is enough
 * @param requiredOwner internal name of the class being invoked
 * @param requiredName  the method being invoked
 * @param severity     what it means if the call is gone
 * @param what         what the call site does, for the failure message
 */
public record ProtectedCallSite(
        String owner,
        String methodName,
        String requiredOwner,
        String requiredName,
        Severity severity,
        String what) {

    /** How bad it is if this call is not in the bytecode. */
    public enum Severity {
        /**
         * The engine's safety guarantee depends on this call. Without it the server runs and
         * produces correct-looking results with no ownership enforcement at all, which is the
         * failure mode this whole check exists for.
         */
        FATAL,
        /**
         * The call carries instrumentation or a non-load-bearing optimisation. Its absence makes
         * measurements wrong rather than making the engine unsafe.
         */
        WARN
    }

    /**
     * {@return the simple class name, for messages}
     */
    public String simpleOwner() {
        return owner.substring(owner.lastIndexOf('/') + 1);
    }

    /**
     * {@return the engine call, for messages}
     */
    public String requiredCall() {
        return requiredOwner.substring(requiredOwner.lastIndexOf('/') + 1) + "." + requiredName;
    }

    private static final String ENGINE = "net/neoforged/neoforge/tessera/Tessera";
    private static final String TICK_LOOP = "net/neoforged/neoforge/tessera/tick/RegionTickLoop";
    private static final String TRANSFER = "net/neoforged/neoforge/tessera/transfer/EntityTransfer";
    private static final String NAVIGATIONS = "net/neoforged/neoforge/tessera/ai/ActiveNavigations";
    private static final String SPAWNS = "net/neoforged/neoforge/tessera/spawn/RegionizedSpawns";

    /**
     * The call sites worth checking, derived from {@code patches/} rather than from memory.
     * <p>
     * This is not every engine call in the patch set — {@code ensureOwned} appears in a dozen
     * places and losing one of them narrows the check rather than removing it. These are the ones
     * whose disappearance changes what the engine <i>is</i>: the two ownership fast paths, the two
     * ticking decompositions, the level claim, the deferred-task guard and the transfer protocol.
     * <p>
     * Both measured incidents are on this list. Lithium's {@code @Overwrite} removes entry 1
     * entirely; C2ME's head injection leaves entry 1 in place and jumps over it, which is why the
     * verifier reports what was inserted <i>before</i> a call as well as whether the call survives.
     */
    public static final List<ProtectedCallSite> ALL = List.of(
            new ProtectedCallSite(
                    "net/minecraft/server/level/ServerChunkCache", "getChunk",
                    ENGINE, "ownsChunk", Severity.FATAL,
                    "the region-ownership fast path: a worker reading a chunk its own region owns answers "
                            + "directly instead of handing the read to the server thread, which is parked at the tick "
                            + "barrier waiting for that worker. Without it every off-thread read is a hand-off."),
            new ProtectedCallSite(
                    "net/minecraft/server/level/ServerChunkCache", "getChunkNow",
                    ENGINE, "ownsChunk", Severity.FATAL,
                    "the same fast path for the non-blocking read. Without it, owned chunks answer null and push "
                            + "callers onto the blocking path they were avoiding."),
            new ProtectedCallSite(
                    "net/minecraft/server/level/ServerChunkCache$MainThreadExecutor", "pollTask",
                    ENGINE, "mayRunGlobalTasks", Severity.FATAL,
                    "the guard that stops level-wide chunk tasks running under a claim too narrow to cover them, "
                            + "while still permitting the blocking wait that would otherwise deadlock."),
            new ProtectedCallSite(
                    "net/minecraft/server/level/ServerLevel", "tick",
                    TICK_LOOP, "entityBuckets", Severity.FATAL,
                    "entity ticking bucketed by owning region. Without it every entity in the level ticks under "
                            + "whatever claim the caller happens to hold."),
            new ProtectedCallSite(
                    "net/minecraft/world/level/Level", "tickBlockEntities",
                    TICK_LOOP, "blockEntityBuckets", Severity.FATAL,
                    "block-entity ticking bucketed by owning region."),
            new ProtectedCallSite(
                    "net/minecraft/server/MinecraftServer", "tickChildren",
                    ENGINE, "enterLevelRegion", Severity.FATAL,
                    "the level-wide claim taken for the duration of each level's tick. This is the claim every "
                            + "narrower one nests inside; without it nothing below it means anything."),
            new ProtectedCallSite(
                    "net/minecraft/world/level/Level", "setBlock",
                    ENGINE, "ensureOwned", Severity.FATAL,
                    "the ownership assertion on the central block write path."),
            new ProtectedCallSite(
                    "net/minecraft/world/level/Level", "addBlockEntityTicker",
                    ENGINE, "appendMustDefer", Severity.FATAL,
                    "the deferral that stops a region worker appending to the shared ticker list mid-tick."),
            new ProtectedCallSite(
                    "net/minecraft/server/level/ServerLevel", "sendBlockUpdated",
                    NAVIGATIONS, "collectLocalAndPostForeign", Severity.FATAL,
                    "the routing that keeps a path recompute on the thread owning the mob. Without it "
                            + "sendBlockUpdated reverts to vanilla's sweep of every mob in the level, and "
                            + "recomputePath writes another region's entity state from whichever worker wrote "
                            + "the block. Lithium's entity.inactive_navigations targets this exact method."),
            // Not one of the engine's own calls — vanilla's. Immersive Engineering attaches its
            // wire-update callback to @At(INVOKE, target = "Ljava/util/Set;iterator()") inside
            // sendBlockUpdated, and the first version of the navigation routing handed that loop a
            // List instead of a Set, deleting the instruction and taking a 470-mod pack down at
            // class load with "Scanned 0 target(s)". The rule that the compatibility surface is the
            // INVOKE instructions inside a method body, not its signature, is written down in the
            // handover and was still not enough; this is the same rule as an assertion.
            new ProtectedCallSite(
                    "net/minecraft/server/level/ServerLevel", "sendBlockUpdated",
                    "java/util/Set", "iterator", Severity.FATAL,
                    "vanilla's own iteration in sendBlockUpdated, which at least one shipped mod injects on by "
                            + "instruction. Restructuring that loop must keep it iterating a java.util.Set."),
            new ProtectedCallSite(
                    "net/minecraft/server/level/ServerLevel", "sendBlockUpdated",
                    "net/minecraft/world/entity/Mob", "getNavigation", Severity.FATAL,
                    "vanilla's own call inside the same loop. Handing the loop navigations instead of mobs "
                            + "removes it, which is a compatibility surface change even though nothing of the "
                            + "engine's is lost."),
            new ProtectedCallSite(
                    "net/minecraft/world/entity/ai/navigation/PathNavigation", "stop",
                    NAVIGATIONS, "pathChanged", Severity.FATAL,
                    "one of the four path-assignment hooks that keep the active-navigation set in step with "
                            + "PathNavigation.path. A missing hook does not fail — it silently stops mobs "
                            + "reacting to the world, or leaks a navigation that is filtered forever."),
            new ProtectedCallSite(
                    "net/minecraft/world/entity/ai/navigation/PathNavigation", "moveTo",
                    NAVIGATIONS, "pathChanged", Severity.FATAL,
                    "the path-assignment hook on the busiest of the four sites: every mob that starts "
                            + "following a path passes through here."),
            new ProtectedCallSite(
                    "net/minecraft/server/level/ServerLevel", "addEntity",
                    SPAWNS, "postIfForeign", Severity.FATAL,
                    "the routing that sends a spawn landing outside the current claim to the region that owns "
                            + "the ground, instead of writing it there from this thread. Without it vanilla's own "
                            + "NaturalSpawner writes into a foreign region's entity storage: its pack loop walks the "
                            + "spawn position by up to five blocks per pack member with no chunk bound, so a pack "
                            + "starting near a region edge lands outside it. Measured on ATM10, 8 occurrences."),
            // Vanilla's own instruction in the same method. The routing above returns early when it
            // posts, which means this call is deliberately skipped on that path — so a presence check
            // is the only thing standing between a future refactor and an addEntity that no longer
            // inserts anything at all. Same rule as the sendBlockUpdated pair below it in spirit: the
            // compatibility surface is the instruction, and this one is the method's whole purpose.
            new ProtectedCallSite(
                    "net/minecraft/server/level/ServerLevel", "addEntity",
                    "net/minecraft/world/level/entity/PersistentEntitySectionManager", "addNewEntity", Severity.FATAL,
                    "vanilla's insert into the entity storage. If the routing above ever returns early on every "
                            + "path, or a mod overwrites the method, entities stop entering the world and the only "
                            + "symptom is an empty world that logs nothing."),
            new ProtectedCallSite(
                    "net/minecraft/world/entity/Entity", "handlePortal",
                    TRANSFER, "beginPortalTransfer", Severity.WARN,
                    "the asynchronous entity transfer protocol. Losing it falls back to vanilla's synchronous "
                            + "cross-level change, which mutates two regions from one thread."),
            new ProtectedCallSite(
                    "net/minecraft/server/level/ServerChunkCache$MainThreadExecutor", "managedBlock",
                    ENGINE, "enterChunkWait", Severity.WARN,
                    "the scope that distinguishes a blocking chunk wait from an opportunistic drain. Losing it "
                            + "reintroduces the first of the two measured deadlocks."),
            // The partition's membership pair. WARN rather than FATAL on purpose: a partition that
            // stops shrinking is not unsafe — regions merely swallow everything and never split, so
            // ownership still holds and the loss is parallelism, not correctness. The two entries
            // also back each other up, and a FATAL that fires because one of two redundant calls
            // went missing is the false alarm this class's own documentation warns about.
            new ProtectedCallSite(
                    "net/minecraft/server/level/ChunkMap", "onFullChunkStatusChange",
                    ENGINE, "admitChunk", Severity.WARN,
                    "the moment ground enters the partition. Paired with the release below in the same method: "
                            + "membership is one question and admitting on one predicate while releasing on another "
                            + "is how the partition came to own sections whose chunks answered `execute if loaded` "
                            + "with no."),
            new ProtectedCallSite(
                    "net/minecraft/server/level/ChunkMap", "processUnloads",
                    ENGINE, "releaseChunk", Severity.WARN,
                    "the backstop that retires a section once its holder is dropped. It was the only release path "
                            + "for one build, and before it existed the partition measured 105 sections added and 0 "
                            + "removed over a whole run — with no error, because a partition that only grows looks "
                            + "exactly like a busy server."),
            // The POI level-wide state checks. They are now half of a repair rather than a
            // detector: the containers underneath are concurrent, and these assert the other half of
            // why that is enough - that a worker only ever touches its own sections. Measured at
            // 5 545 454 accesses with none outside the caller's claim. Losing one of these does not
            // reintroduce the crash, it removes the evidence that the premise still holds, which is
            // the condition that produced "0 violations of 36 620 678 checks" beside a corrupted
            // village graph.
            //
            // AI-improvement mods are the realistic threat: several rewrite village-distance
            // queries, and the blacklist only catches ids somebody wrote down.
            new ProtectedCallSite(
                    "net/minecraft/world/entity/ai/village/poi/PoiManager", "sectionsToVillage",
                    ENGINE, "requireOwnSection", Severity.FATAL,
                    "the check on the door this defect came through: MoveThroughVillageGoal.canUse reaches "
                            + "sectionsToVillage from whichever region worker ticks the mob, and runAllUpdates "
                            + "mutates a level-wide priority queue. Two regions with village-going mobs corrupt it."),
            new ProtectedCallSite(
                    "net/minecraft/world/entity/ai/village/poi/PoiManager", "setDirty",
                    ENGINE, "requireOwnSection", Severity.FATAL,
                    "the same graph reached by every POI block placed or broken — beds, workstations, portals — "
                            + "through onBlockStateChange, on the worker that owns the block."),
            new ProtectedCallSite(
                    "net/minecraft/world/entity/ai/village/poi/PoiManager", "onSectionLoad",
                    ENGINE, "requireOwnSection", Severity.FATAL,
                    "the same graph reached by chunk loading."),
            new ProtectedCallSite(
                    "net/minecraft/world/level/chunk/storage/SectionStorage", "getOrLoad",
                    ENGINE, "requireOwnSection", Severity.FATAL,
                    "the second unsynchronised structure in the same object: one Long2ObjectOpenHashMap per level, "
                            + "written by readColumn on first touch of a section. Every villager brain reaches it."),
            // WARN, and the distinction is the whole point of the enum. This one sits on the
            // legitimate level-wide path and must always pass; losing it does not make the engine
            // unsafe, it makes the four above unreadable — a clean run stops being distinguishable
            // from a run where nothing was reached.
            new ProtectedCallSite(
                    "net/minecraft/world/entity/ai/village/poi/PoiManager", "tick",
                    ENGINE, "requireLevelWideClaim", Severity.WARN,
                    "the witness for the four POI checks above: the one POI path that runs level-wide and must "
                            + "therefore always pass. Without it, 'no violations' cannot be told from 'never ran'."),
            // The other three level-wide structures mob AI reaches, found by asking of every mutable
            // field on ServerLevel the question PoiManager was found by. Unlike POI these were never
            // observed crashing - they are on this list because the code path is there and the
            // structure is shared, which is exactly the evidence PoiManager had the day before
            // somebody else's server produced a stack trace.
            new ProtectedCallSite(
                    "net/minecraft/world/level/levelgen/structure/StructureCheck", "checkStart",
                    ENGINE, "requireOwnChunk", Severity.FATAL,
                    "the cache that writes on its read path: checkStart does a nested computeIfAbsent on two "
                            + "level-wide maps, and cat AI plus every monster spawn rule that asks about a fortress "
                            + "reaches it from a region worker. It has no bounded radius to argue safety from, so "
                            + "this counter is the only thing that says whether the entries are disjoint."),
            new ProtectedCallSite(
                    "net/minecraft/world/level/levelgen/structure/StructureCheck", "incrementReference",
                    ENGINE, "requireOwnChunk", Severity.FATAL,
                    "the structure reference count, read-modify-written through compute. A lost update is a "
                            + "structure that forgets it was already generated."),
            new ProtectedCallSite(
                    "net/minecraft/world/entity/raid/Raids", "getNearbyRaid",
                    ENGINE, "requireOwnBlock", Severity.FATAL,
                    "the raid handed to villager AI. The container is concurrent, which covers walking the map; "
                            + "the raid itself is a shared mutable object, and this says whether the one returned is "
                            + "centred on ground the caller owns. The 96-block search radius is why it should be."),
            new ProtectedCallSite(
                    "net/minecraft/world/ticks/LevelTicks", "schedule",
                    ENGINE, "requireOwnChunk", Severity.FATAL,
                    "the scheduled-tick queues. This call site previously held ensureOwnedByTickThread, which "
                            + "asks whether the caller holds ANY region - a question every worker answers yes to, "
                            + "so it could not fail. It is now pointed at the chunk being scheduled."));

    /**
     * {@return every protected call site declared on {@code internalClassName}}
     */
    public static List<ProtectedCallSite> forClass(String internalClassName) {
        return ALL.stream().filter(site -> site.owner.equals(internalClassName)).toList();
    }

    /**
     * {@return the internal names of every class carrying a protected call site}
     */
    public static List<String> ownerClasses() {
        return ALL.stream().map(ProtectedCallSite::owner).distinct().toList();
    }
}
