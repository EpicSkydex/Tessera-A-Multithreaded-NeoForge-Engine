/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.spawn;

import com.mojang.logging.LogUtils;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.RegionSections;
import org.slf4j.Logger;

/**
 * The spawn call site's view of {@link SpawnRouter} — one router per level, and the translation from
 * an {@link Entity} to the section it is being added at.
 *
 * <h2>Where this is called from</h2>
 * {@code ServerLevel.addEntity}, at the head, before the ownership assertion that used to be the
 * only thing there. Every non-player spawn path in the game funnels through that method —
 * {@code addFreshEntity}, {@code addFreshEntityWithPassengers}, {@code addWithUUID},
 * {@code addDuringTeleport} — so there is no second entry point to forget about. Players do not:
 * {@code addPlayer} calls the entity manager directly, which is the behaviour wanted here anyway.
 *
 * <h2>What the caller is told</h2>
 * A posted spawn reports success. The entity is not in the world yet, but it will be, one tick
 * later on the thread that owns the ground — and the callers that read the return value use it to
 * decide whether to consume an item or play a sound, for which "accepted" is the true answer.
 * Reporting failure would make a spawn egg spawn a mob and keep the egg.
 * <p>
 * {@code EntityJoinLevelEvent} fires inside the entity manager, downstream of the routing decision,
 * so it fires exactly once and on the owning thread. That is also the thread a handler should see:
 * an event fired on a worker that does not own the ground is the same defect one level up.
 */
public final class RegionizedSpawns {
    private static final Logger LOGGER = LogUtils.getLogger();

    private static final Map<ResourceKey<Level>, SpawnRouter<Entity>> BY_LEVEL = new ConcurrentHashMap<>();

    /**
     * Spawns that were posted, but whose entity was gone by the time the message ran.
     * <p>
     * Not an error. A tick passes between posting and delivery, and something may legitimately
     * discard the entity in it. It is counted because the alternative — inserting a removed entity —
     * is worse, and because a large number here would mean the latency is being noticed by something.
     */
    private static final LongAdder ABANDONED = new LongAdder();

    /**
     * Adds that never reached the router: players, and anything on a client level.
     * <p>
     * Not a decision this class makes, but an exit it takes, and the difference did not matter until
     * an ownership violation at the assertion downstream had to be attributed to one of them. The
     * decline paths are only a diagnosis if they are exhaustive.
     */
    private static final LongAdder EXEMPT = new LongAdder();

    private RegionizedSpawns() {}

    /**
     * Routes a spawn to the region owning its position, when that is not the region held here.
     *
     * @return {@code true} when the spawn has been posted elsewhere and the caller must return
     *         without inserting anything
     */
    public static boolean postIfForeign(ServerLevel level, Entity entity) {
        if (level.isClientSide() || entity instanceof ServerPlayer) {
            // A player is a watcher, not a spawn; its arrival is a level-wide phase and deferring it
            // by a tick would defer everything keyed to it. Unreachable through addPlayer, guarded
            // here because addDuringTeleport and addWithUUID also reach addEntity.
            //
            // Counted, because for a long time it was not. Every other way out of this method
            // increments something, so the counters looked exhaustive — and then a teleport storm
            // produced 11 ownership violations at the assertion below with `unattributed` and
            // `unclaimed` both at zero, which the handover's explanation of those violations cannot
            // account for. An exit that returns without counting is an exit nobody can measure.
            EXEMPT.increment();
            return false;
        }

        long section = RegionSections.fromBlock(entity.blockPosition());
        return routerFor(level).postIfForeign(section, entity, subject -> {
            if (subject.isRemoved()) {
                ABANDONED.increment();
                return;
            }
            level.addFreshEntity(subject);
        });
    }

    /** {@return the router for {@code level}, creating it on first use} */
    public static SpawnRouter<Entity> routerFor(ServerLevel level) {
        return BY_LEVEL.computeIfAbsent(
                level.dimension(), dimension -> new SpawnRouter<>(Tessera.regionizerFor(dimension)));
    }

    /** Logs what the routing did, for the shutdown summary. */
    public static void logSummary() {
        long posted = routed();
        long applied = applied();
        long local = local();
        long unattributed = unattributed();
        long unclaimed = unclaimed();

        LOGGER.info(
                "[Tessera] Spawns: {} inserted under the caller's own claim, {} on ground no region owns, "
                        + "{} under no claim at all, {} exempt (players and client levels); "
                        + "{} routed to the owning region over the inbox, {} applied on arrival, "
                        + "{} delivered through this call site again ({} onto ground that had retired), "
                        + "{} abandoned",
                local, unattributed, unclaimed, EXEMPT.sum(), posted, applied, delivered(),
                groundRetiredUnderDelivery(), ABANDONED.sum());

        if (posted != applied) {
            // The §2 failure, in its new home: a posted counter that outruns its applied counter is
            // the signature of messages dying with a region rather than being delivered.
            LOGGER.error(
                    "[Tessera] {} routed spawn(s) were never delivered — entities were dropped, not deferred",
                    posted - applied);
        }
    }

    /** {@return posted spawns whose entity had been removed before the message ran} */
    public static long abandoned() {
        return ABANDONED.sum();
    }

    /** {@return adds that never reached the router — players, and client levels} */
    public static long exempt() {
        return EXEMPT.sum();
    }

    /**
     * {@return inserts that were themselves the delivery of a previously posted spawn}
     * <p>
     * On the panel because a delivery runs the ownership assertion again, deliberately: the
     * partition may have changed hands between posting and delivery, and that is a fact worth
     * reporting rather than hiding. Which makes this a candidate explanation for a violation, and
     * an unexposed candidate explains nothing.
     */
    public static long delivered() {
        return sum(SpawnRouter::delivered);
    }

    /**
     * {@return deliveries that arrived to find their ground had left the partition}
     * <p>
     * The explanation for the ownership violations at {@code ServerLevel.addEntity}. It should track
     * the violation count at that call site one for one; a divergence means something else is
     * reaching that assertion and this attribution is no longer the whole story.
     */
    public static long groundRetiredUnderDelivery() {
        return sum(SpawnRouter::groundRetiredUnderDelivery);
    }

    /** {@return deliveries that arrived about a different section than they were posted for} */
    public static long deliveredElsewhere() {
        return sum(SpawnRouter::deliveredElsewhere);
    }

    // --- live totals, for the monitor ------------------------------------------------------------
    //
    // Summed across levels on read rather than kept as a second set of adders. The panel refreshes a
    // few times a second over a handful of levels, so the walk costs nothing, and one number that is
    // derived from the per-level routers cannot drift away from them the way a parallel counter can.

    /** {@return spawns handed to the owning region's inbox, across every level} */
    public static long routed() {
        return sum(SpawnRouter::posted);
    }

    /**
     * {@return routed spawns whose message ran on the owning region's thread, across every level}
     * <p>
     * Displayed against {@link #routed()} and not alone. Equal means every deferred spawn arrived;
     * a shortfall means entities were dropped rather than delayed, which is the one outcome this
     * routing was built to avoid and the only one that would not announce itself.
     */
    public static long applied() {
        return sum(SpawnRouter::applied);
    }

    /** {@return spawns that belonged to the claim the caller already held, across every level} */
    public static long local() {
        return sum(SpawnRouter::local);
    }

    /** {@return spawns on ground no region owns, across every level} */
    public static long unattributed() {
        return sum(SpawnRouter::unattributed);
    }

    /** {@return spawns requested under no claim at all, across every level} */
    public static long unclaimed() {
        return sum(SpawnRouter::unclaimed);
    }

    private static long sum(java.util.function.ToLongFunction<SpawnRouter<Entity>> counter) {
        long total = 0;
        for (SpawnRouter<Entity> router : BY_LEVEL.values()) {
            total += counter.applyAsLong(router);
        }
        return total;
    }
}
