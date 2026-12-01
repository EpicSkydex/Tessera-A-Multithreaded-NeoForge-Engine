/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.ai;

import com.mojang.logging.LogUtils;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.RegionizedData;
import net.neoforged.neoforge.tessera.thread.RegionContext;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.slf4j.Logger;

/**
 * The set of navigations that currently have a path, and the routing that keeps a path recompute on
 * the thread that owns the mob.
 *
 * <h2>What this replaces</h2>
 * Vanilla's {@code ServerLevel.sendBlockUpdated} walks {@code navigatingMobs} — <i>every</i> mob in
 * the level, because {@code EntityCallbacks.onTrackingStart} adds every one of them — and calls
 * {@code shouldRecomputePath} on each. On a populated server that is a full sweep of the level's
 * mobs for every block write whose collision shape changed.
 *
 * <h2>Why it is a correctness fix and not only a speed-up</h2>
 * The performance is the smaller half. {@code PathNavigation.recomputePath} nulls and reassigns
 * {@code this.path}, writes {@code timeLastRecompute} and {@code hasDelayedRecomputation}, and
 * {@code createPath} walks the world around <i>the mob</i> rather than around the block that
 * changed. Vanilla runs all of that synchronously on whichever thread wrote the block, against mobs
 * belonging to any region in the level — so under a regionised tick a worker holding region A's
 * claim reads region B's ground and writes region B's entity state. That is the largest unaudited
 * write the engine had left.
 * <p>
 * Here the filtered navigations are split by owner: the ones this thread's claim covers are handed
 * back for vanilla's loop to recompute inline exactly as before, and the rest are posted to their
 * own region's inbox, where they run at the start of that region's next tick under its claim.
 *
 * <h2>Why deferring is not a behaviour change worth arguing about</h2>
 * Vanilla already defers this. {@code recomputePath} recomputes only if more than 20 ticks have
 * passed since the last one; otherwise it sets {@code hasDelayedRecomputation} and
 * {@code PathNavigation.tick} performs the recompute on the mob's <i>own</i> next tick. Every
 * recompute that lands inside that 20-tick window is already asynchronous with respect to the block
 * write. Routing through the inbox reuses those semantics rather than inventing new ones.
 *
 * <h2>State classification</h2>
 * Identity-keyed, level-wide, so per the taxonomy it stays shared and is made lock-free rather than
 * partitioned — the same answer as {@code EntityLookup} and {@code navigatingMobs}. Ownership can
 * split anything keyed by position, but {@code sendBlockUpdated} has to answer for the whole level
 * from any thread, and a region-bounded set would be wrong rather than narrower.
 *
 * <h2>Bounded exception, stated out loud</h2>
 * {@code shouldRecomputePath} reads {@code mob.getX/Y/Z()}, and this class runs that filter over
 * navigations the calling thread does not own. Partitioning that read away needs the set bucketed
 * by chunk section and maintained across entity movement, which is region-lifetime position-keyed
 * state owing real migration on merge and split. It is deliberately not done: the read is unchanged
 * from vanilla and performed over a strictly smaller set than vanilla uses, no write is involved,
 * and the worst consequence of a stale position is a recompute scheduled that would have been
 * skipped — the same imprecision as a mob reacting one tick late.
 */
public final class ActiveNavigations {
    private static final Logger LOGGER = LogUtils.getLogger();

    /**
     * Navigations that currently hold a path, each mapped to the mob it belongs to.
     * <p>
     * {@link PathNavigation} does not override {@code equals}/{@code hashCode}, so lookup is by
     * identity, which is what it must be.
     * <p>
     * The mob is carried rather than read back from the navigation for two reasons.
     * {@code PathNavigation.mob} is {@code protected} and widening it would need an access
     * transformer, which only takes effect on a fresh {@code setup} and therefore costs a
     * re-application of every patched source edit. And it would be wrong anyway: some mobs swap
     * their navigation — {@code Drowned} keeps a ground and a water one and reassigns
     * {@code this.navigation} as it enters and leaves water — so {@code mob.getNavigation()} is not
     * reliably the navigation whose path just changed.
     */
    private final Map<PathNavigation, Mob> active = new ConcurrentHashMap<>();

    /**
     * Vanilla's re-entrancy flag, made tick-local.
     * <p>
     * {@code ServerLevel.isUpdatingNavigations} is a single level-wide {@code volatile boolean}
     * written by every thread that calls {@code sendBlockUpdated}. With two regions writing blocks
     * in the same tick, one worker sets it while another clears it, and all three guards that read
     * it fire spuriously — the recursion check in {@code sendBlockUpdated} and the two in
     * {@code EntityCallbacks}. All three call {@code Util.logAndPauseIfInIde}, which pauses the game
     * in a development IDE, so the failure is loud and completely misleading.
     * <p>
     * It is the textbook tick-local case: false between calls, so it needs no identity beyond
     * "whoever is running right now", and merge or split cannot disturb what is not there when they
     * happen. The vanilla field keeps being written for anything that shadows it; only the guards
     * read this instead.
     */
    private static final RegionizedData<boolean[]> UPDATING = new RegionizedData<>(level -> new boolean[1]);

    private static final LongAdder ACTIVATED = new LongAdder();
    private static final LongAdder DEACTIVATED = new LongAdder();
    private static final LongAdder CANDIDATES_LOCAL = new LongAdder();
    private static final LongAdder RECOMPUTES_POSTED = new LongAdder();
    private static final LongAdder POSTS = new LongAdder();
    /**
     * Posted recomputes that the owning region actually acted on.
     * <p>
     * The point of counting this separately from {@link #RECOMPUTES_POSTED} is that routing posts
     * every foreign navigation and lets the owner apply vanilla's filter. If applied stays near
     * posted, eager posting is right. If it is a small fraction, the sender should run the filter
     * before posting — it reads the same foreign mob position either way, so pre-filtering costs
     * nothing that has not already been accepted, and saves the message. The ratio decides it, and
     * a load run is the only thing that can produce the ratio.
     */
    private static final LongAdder RECOMPUTES_APPLIED = new LongAdder();

    private static final LongAdder INCONSISTENCIES = new LongAdder();

    /**
     * Records that {@code navigation} gained or lost its path.
     * <p>
     * Called from every site in {@code PathNavigation} that assigns {@code this.path}. Membership is
     * decided by {@code getPath() != null} alone and deliberately not by {@code isDone()}: a path
     * finishes without any assignment happening, so testing it here would let the set drift out of
     * step with the field it mirrors. A finished path in the set costs one filter call, which
     * {@code shouldRecomputePath} rejects immediately.
     */
    public static void pathChanged(Level level, Mob mob, PathNavigation navigation) {
        if (level instanceof ServerLevel serverLevel) {
            serverLevel.tesseraActiveNavigations.update(mob, navigation);
        }
    }

    private void update(Mob mob, PathNavigation navigation) {
        if (navigation.getPath() != null) {
            if (this.active.put(navigation, mob) == null) {
                ACTIVATED.increment();
            }
        } else if (this.active.remove(navigation) != null) {
            DEACTIVATED.increment();
        }
    }

    /**
     * Removes a mob's navigation when it stops being tracked.
     * <p>
     * Without this a mob that despawns mid-path leaks its navigation into the map for the lifetime
     * of the level, and every later block update filters it forever. This handles the mob's current
     * navigation; one it swapped away from is caught by the removed-mob sweep in
     * {@link #collectLocalAndPostForeign}, which costs nothing because that loop is already running.
     */
    public void forget(Mob mob) {
        if (this.active.remove(mob.getNavigation()) != null) {
            DEACTIVATED.increment();
        }
    }

    /**
     * {@return the navigations to recompute on this thread, having posted the rest to their owners}
     * <p>
     * The returned list is what vanilla's loop in {@code sendBlockUpdated} then iterates; its body
     * is unchanged, so anything injected into {@code shouldRecomputePath} or the {@code List.add}
     * that follows is unaffected.
     *
     * @param level   the level the block changed in
     * @param changed the block position that changed
     */
    public Set<Mob> collectLocalAndPostForeign(ServerLevel level, BlockPos changed) {
        if (this.active.isEmpty()) {
            return Set.of();
        }

        List<PathNavigation> candidates = new ArrayList<>();
        List<Region> owners = new ArrayList<>();

        for (Map.Entry<PathNavigation, Mob> entry : this.active.entrySet()) {
            PathNavigation navigation = entry.getKey();
            Mob mob = entry.getValue();

            // Self-healing sweep: a mob that despawned, changed level, or swapped to a different
            // navigation object leaves an entry nothing else would ever remove. Doing it here costs
            // nothing, because this loop is already walking every entry.
            if (mob.isRemoved() || mob.level() != level) {
                if (this.active.remove(navigation) != null) {
                    DEACTIVATED.increment();
                }
                continue;
            }

            candidates.add(navigation);
            owners.add(ownerOf(level, mob));
        }

        BlockPos position = changed.immutable();
        List<PathNavigation> local = route(candidates, owners, TickThread.currentContext(),
                navigation -> navigation.shouldRecomputePath(position), (owner, navigations) -> {
                    POSTS.increment();
                    RECOMPUTES_POSTED.add(navigations.size());
                    owner.inbox().post(() -> {
                        for (PathNavigation navigation : navigations) {
                            // Re-tested on the owner's thread rather than trusting the sender's filter: the
                            // mob has moved since, and its position is the read that was only approximate
                            // over there. Here it is exact, because this thread owns the mob.
                            if (navigation.shouldRecomputePath(position)) {
                                RECOMPUTES_APPLIED.increment();
                                navigation.recomputePath();
                            }
                        }
                    });
                });

        // Mobs, in a java.util.Set, because that is what vanilla's loop iterates and mods inject on
        // the instruction rather than on the meaning. Immersive Engineering attaches its wire-update
        // callback to @At(INVOKE, target = "Ljava/util/Set;iterator()Ljava/util/Iterator;") inside
        // sendBlockUpdated; handing that loop a List of navigations deleted the instruction and took
        // a 470-mod pack down at class load with "Scanned 0 target(s)". The loop then calls
        // getNavigation() itself, exactly as vanilla does — which is also the more faithful shape,
        // since a mob that swapped navigation gets its current one rather than the one recorded here.
        Set<Mob> localMobs = new LinkedHashSet<>();
        for (PathNavigation navigation : local) {
            Mob mob = this.active.get(navigation);
            if (mob != null) {
                localMobs.add(mob);
            }
        }
        return localMobs;
    }

    /**
     * Splits {@code items} into the ones {@code context} may act on and the ones it may not, handing
     * the second group to {@code post} grouped by owner.
     * <p>
     * Free of Minecraft types on purpose. The routing rule is the part of this feature that decides
     * whether a write lands on the right thread, and it is the part that cannot be checked by
     * reading it — so it has to be testable against real {@link Region}s without a world, a mob or a
     * server. Everything above it is bookkeeping.
     * <p>
     * One message per owner rather than one per item, so a block update costs at most as many
     * messages as there are regions holding pathing mobs.
     *
     * @param items   the candidates, positionally paired with {@code owners}
     * @param owners  the region owning each candidate; {@code null} where it could not be determined
     * @param context the claim held by the calling thread, or {@code null} outside a region tick
     * @param post    receives each foreign group
     * @return the candidates the caller may handle itself
     */
    public static <T> List<T> route(
            List<T> items,
            List<Region> owners,
            RegionContext context,
            java.util.function.Predicate<T> worthPosting,
            java.util.function.BiConsumer<Region, List<T>> post) {
        List<T> local = new ArrayList<>();
        Map<Region, List<T>> foreign = null;

        for (int i = 0; i < items.size(); i++) {
            Region owner = owners.get(i);
            if (owner == null || context == null || context.region().contains(owner)) {
                // No owner means no ground to attribute it to, and no context means this is not a
                // region tick at all — a command, a mod thread, worldgen. Both keep vanilla's
                // behaviour, which is to handle it right here.
                local.add(items.get(i));
                continue;
            }

            // Pre-filter before spending a message. Measured: without this, a run posted 1 023 655
            // recomputes of which zero would have done anything. That is structural rather than bad
            // luck — shouldRecomputePath only reaches about as far as the path has nodes left, and
            // two distinct regions are always at least 128 blocks apart, so a block change in one
            // region cannot normally touch a path owned by another. The filter reads the foreign
            // mob's position, which is the bounded exception this class already declares and takes
            // either way; running it here costs nothing new and saves the message.
            if (!worthPosting.test(items.get(i))) {
                continue;
            }

            if (foreign == null) {
                foreign = new HashMap<>();
            }
            foreign.computeIfAbsent(owner, key -> new ArrayList<>()).add(items.get(i));
        }

        if (foreign != null) {
            foreign.forEach(post);
        }

        CANDIDATES_LOCAL.add(local.size());
        return local;
    }

    /**
     * {@return the region owning {@code mob}, or {@code null} if its ground is not in the partition}
     * <p>
     * <b>A read, never {@code adopt}.</b> Every other attribution in this engine goes through
     * {@code ThreadedRegionizer.adopt}, which brings unknown ground into the partition and therefore
     * never returns null. It cannot be used here: on a miss {@code adopt} reaches
     * {@code addSection}, and that <i>merges every region near the new section into one</i>.
     * Structural changes are legal only in the global phase with no region ticking, and this runs
     * inside a region tick, on a worker, under a narrowed claim. Every existing {@code adopt} call
     * site is on the server thread during a level-wide phase; this one would have been the first
     * that is not, and the failure would have been a partition mutated underneath the workers
     * iterating it.
     * <p>
     * So it reads. Ground the partition has not seen yields {@code null}, which {@link #route}
     * treats as unattributable and keeps local — vanilla's behaviour, and the correct one: a mob on
     * ground no region owns has no owning thread to defer to.
     */
    private static Region ownerOf(ServerLevel level, Mob mob) {
        BlockPos position = mob.blockPosition();
        return Tessera.regionizerFor(level.dimension())
                .regionAt(RegionSections.fromChunk(position.getX() >> 4, position.getZ() >> 4));
    }

    // --- vanilla's re-entrancy flag, made tick-local ------------------------------------------

    /** {@return whether <i>this</i> thread is inside a navigation update for {@code level}} */
    public static boolean isUpdatingNavigations(Level level) {
        return UPDATING.get(level)[0];
    }

    /** Marks this thread as being inside, or no longer inside, a navigation update. */
    public static void setUpdatingNavigations(Level level, boolean updating) {
        UPDATING.get(level)[0] = updating;
    }

    // --- invariant ----------------------------------------------------------------------------

    /**
     * {@return whether the active set agrees with {@code navigatingMobs}}
     * <p>
     * Ported from Lithium, which ships the same check for the same reason: this set is maintained by
     * hooks at four assignment sites, and a missed hook does not fail, it silently stops mobs
     * reacting to the world. Intended for a debug run or a test, not the tick path — it is O(mobs).
     */
    public boolean isConsistentWith(Set<Mob> navigatingMobs) {
        int expected = 0;
        for (Mob mob : navigatingMobs) {
            PathNavigation navigation = mob.getNavigation();
            boolean shouldBeActive = navigation.getPath() != null;
            if (shouldBeActive != this.active.containsKey(navigation)) {
                INCONSISTENCIES.increment();
                return false;
            }
            if (shouldBeActive) {
                expected++;
            }
        }
        return this.active.size() == expected;
    }

    /** {@return how many navigations currently hold a path} */
    public int activeCount() {
        return this.active.size();
    }

    // --- telemetry ----------------------------------------------------------------------------

    public static long activated() {
        return ACTIVATED.sum();
    }

    public static long deactivated() {
        return DEACTIVATED.sum();
    }

    /**
     * {@return navigations handed to vanilla's loop for this thread to filter}
     * <p>
     * Candidates, not recomputes. Vanilla's loop applies {@code shouldRecomputePath} itself and its
     * body must stay verbatim, so the engine cannot count what it actually did without moving code
     * other mods inject into. Named for what it is: a run reporting 563 321 of these performed
     * nothing like that many recomputes, and a counter whose name overstates it is how this project
     * has previously spent a session drawing the wrong conclusion.
     */
    public static long localCandidates() {
        return CANDIDATES_LOCAL.sum();
    }

    /**
     * {@return navigations handed to their owning region rather than recomputed on the spot}
     * <p>
     * <b>The positive control for this whole feature.</b> Zero in a parallel run means the
     * cross-region path never executed and nothing about it was tested — which needs at least two
     * regions holding pathing mobs while one of them writes blocks. A single populated area produces
     * one region and therefore no posts, for the same reason it produces no barriers.
     */
    public static long recomputesPosted() {
        return RECOMPUTES_POSTED.sum();
    }

    public static long posts() {
        return POSTS.sum();
    }

    /** {@return posted recomputes the owning region acted on; see the field for why it is separate} */
    public static long recomputesApplied() {
        return RECOMPUTES_APPLIED.sum();
    }

    public static long inconsistencies() {
        return INCONSISTENCIES.sum();
    }

    /** Logs the navigation counters, for the shutdown summary. */
    public static void logSummary() {
        LOGGER.info("[Tessera] Navigations: {} activated, {} deactivated; path recomputes: {} local candidate(s) for this thread to filter, {} recompute(s) posted to an owning region over {} message(s), {} applied on arrival",
                activated(), deactivated(), localCandidates(), recomputesPosted(), posts(), recomputesApplied());
        if (inconsistencies() > 0) {
            LOGGER.error("[Tessera] {} navigation set inconsistency/inconsistencies — a path assignment site is not hooked",
                    inconsistencies());
        }
    }
}
