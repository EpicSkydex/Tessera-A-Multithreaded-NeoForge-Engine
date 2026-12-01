/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.spawn;

import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.thread.RegionContext;
import net.neoforged.neoforge.tessera.thread.TickThread;

/**
 * Decides whether something being added at a position belongs to the region the calling thread
 * holds, and posts it to the region that does own it when it does not.
 *
 * <h2>The problem this exists for</h2>
 * A spawn is inserted into the entity storage of the section it stands in. When the inserting thread
 * holds a claim that does not cover that section, it is writing state another region owns, and under
 * parallel ticking that region's worker may be iterating the same storage.
 * <p>
 * The measured case is a mod adding an entity at a position far from the one it is ticking under.
 * Ice and Fire's {@code SeaSerpentEntity.updateScale} constructs its segments and calls
 * {@code addFreshEntity} <i>before</i> positioning them, so they are added at (0, 0, 0) — the spawn
 * region — from a worker holding a region ten thousand blocks away. A mod's reach is unbounded, which
 * is what makes this class necessary.
 *
 * <h3>Not the natural spawner — the arithmetic says it cannot be</h3>
 * This class was written believing vanilla's {@code NaturalSpawner} was the case, because its pack
 * loop walks the spawn position with no chunk bound:
 *
 * <pre>
 *   for (int i = 0; i &lt; packSize; i++) {
 *       x += random.nextInt(6) - random.nextInt(6);
 *       z += random.nextInt(6) - random.nextInt(6);
 *       ...
 *       level.addFreshEntityWithPassengers(mob);
 *   }
 * </pre>
 *
 * It cannot reach a foreign region, and the numbers are worth keeping so nobody re-derives them:
 *
 * <ul>
 * <li>Spawning happens only within 8 chunks of a player
 * ({@code DistanceManager.naturalSpawnChunkCounter} is a
 * {@code FixedPlayerDistanceChunkTracker(8)}), and the walk above adds at most ~20 blocks.
 * Furthest reach from the player: about 163 blocks.</li>
 * <li>That same player's tickets load everything within the view distance, and by
 * {@link net.neoforged.neoforge.tessera.region.RegionSections#MERGE_RADIUS} every adjacent
 * loaded section joins one region. At a view distance of 10 that region reaches 255 blocks
 * out; a <i>different</i> region cannot begin before 384.</li>
 * </ul>
 *
 * 163 against 384. No player count and no chunkloader layout changes it. Three ATM10 runs agree:
 * 1 487 then 2 704 spawns through this call site, every one local, {@code routed} and
 * {@code unattributed} both zero throughout.
 * <p>
 * The 8 ownership violations that prompted this slice — 124 538 checks, all at region edges — were
 * therefore not the steady state. They appeared during rapid teleporting, when chunks load faster
 * than the partition adopts them, and a spawn lands on ground the partition has not seen yet. That
 * case reports {@link #unattributed()} rather than routing, and is still open.
 *
 * <h2>Why posting, and not the two cheaper answers</h2>
 * Rejecting the spawn would delete mobs in an invisible band along every region border — a gameplay
 * difference nobody can see and nobody can debug. Widening the claim to the whole level for the
 * spawn phase would serialise mob spawning across the world, which is exactly the work that scales
 * with world size and exactly what the engine exists to parallelise. Posting keeps vanilla's
 * distribution intact and costs one tick of latency on a natural spawn, which is unobservable.
 * <p>
 * The mechanism is the inbox, and it is only usable for this because sectioned-region inboxes are
 * now actually drained. Before that fix a message posted to a sectioned region was discarded when
 * the region retired, and this routing would have deleted mobs silently — the very outcome it was
 * built to avoid.
 *
 * <h2>Free of Minecraft types, deliberately</h2>
 * Nothing here knows what an entity is. The subject is a type parameter and the insert is a
 * {@link Consumer}, so the decision — which is the part that can be wrong — is driven from a test
 * with {@code String} subjects against a real {@link ThreadedRegionizer}, with merges and splits
 * caused by loading and unloading chunks rather than by calling hooks directly. That is the same
 * shape as {@code SectionWatchers} and for the same reason: a correct method that is never reached
 * looks exactly like a correct method.
 *
 * @param <T> what is being added — an entity in production, a string in the tests
 */
public final class SpawnRouter<T> {
    /**
     * The delivery this thread is running: {@code [0]} the section it was posted for, {@code [1]}
     * how many hops it has made. A hop count of zero means no delivery is in progress.
     *
     * <h2>Why it carries a section and a count, and not a flag</h2>
     * It was a flag, and a delivery inserted unconditionally. The reasoning went as far as it went:
     * a delivery that re-routes could be posted again, and two regions exchanging the same mob would
     * keep it in the mail forever — the mob would never exist and no counter would say so. So the
     * flag suppressed routing outright, and this class said that if the ground had changed hands the
     * ownership assertion downstream would report it rather than this class hiding it.
     * <p>
     * It did report it. Measured on ATM10, 2026-08-02: <b>9 ownership violations in 3 601 250
     * checks, against 9 deliveries, with every other exit at zero.</b> A one-to-one match. Between
     * posting on tick N and delivering on tick N+1 the partition can split, and the message then
     * runs under the old region's claim while the section belongs to a new one. That is a genuine
     * cross-region write — reported, and then performed anyway.
     * <p>
     * <h2>Why the answer is a counter and not a retry</h2>
     * Handing the delivery on to whoever owns the ground now was written, and then deleted, because
     * <b>it cannot happen</b>. Three ways a section can leave the region holding the message, and
     * only one is reachable:
     * <ul>
     * <li><b>Split</b> — {@code ThreadedRegionizer.removeSection} refuses to split a region whose
     * inbox is not empty, and our message is in it. Deferred, not performed.</li>
     * <li><b>Merge</b> — {@code Region.absorb} calls {@code inbox().transferTo}, so the message
     * travels with the ground and the survivor covers it.</li>
     * <li><b>Retire</b> — the chunks unload and the section leaves the partition. Reachable, and
     * this is what a player flying does continuously.</li>
     * </ul>
     * After a retire there is no owner to hand anything to: {@code regionAt} answers null, and
     * posting to a region that does not exist is the silent deletion this design rejects. Nor is the
     * insert unsafe — no region owns that ground, so nothing can be racing for it. It is the
     * {@link #unattributed()} case, arriving through the delivery path instead of the posting path,
     * and what it needed was to be counted as that rather than to look like a routing failure.
     * <p>
     * The section is what keeps this narrow: a spawn at some <i>other</i> position during a delivery
     * is left alone exactly as before, because that is a different question and the blanket guard was
     * right about it. The second slot is reserved for a hop count and is currently only ever 0 or 1;
     * a retry needs it, and a retry needs one of the three cases above to become reachable first.
     * <p>
     * Thread-local rather than a field, because it belongs to the delivering thread and its scope is
     * one message.
     */
    private static final ThreadLocal<long[]> DELIVERY = ThreadLocal.withInitial(() -> new long[2]);

    private final ThreadedRegionizer regionizer;

    private final LongAdder posted = new LongAdder();
    private final LongAdder applied = new LongAdder();
    private final LongAdder local = new LongAdder();
    private final LongAdder unattributed = new LongAdder();
    private final LongAdder unclaimed = new LongAdder();
    private final LongAdder delivered = new LongAdder();
    private final LongAdder groundRetiredUnderDelivery = new LongAdder();
    private final LongAdder deliveredElsewhere = new LongAdder();

    public SpawnRouter(ThreadedRegionizer regionizer) {
        this.regionizer = regionizer;
    }

    /**
     * Routes a spawn at {@code section} to the region that owns it, if that is not the region this
     * thread holds.
     *
     * @param section the section the subject is being added at
     * @param subject what is being added
     * @param insert  how to add it, run later on the owning region's thread
     * @return {@code true} when the spawn has been posted elsewhere and the caller must not insert
     *         it here; {@code false} when the caller should proceed exactly as it would have
     */
    public boolean postIfForeign(long section, T subject, Consumer<T> insert) {
        long[] delivery = DELIVERY.get();
        if (delivery[1] > 0) {
            // This *is* a delivery. Whether it may be inserted here depends on whether the ground
            // still belongs to the claim the message is running under; see the field documentation.
            this.delivered.increment();
            return this.deliverHere(section, delivery);
        }

        RegionContext context = TickThread.currentContext();
        if (context == null) {
            // No claim held at all. That is either a phase the engine does not govern or a genuine
            // violation, and either way it is not this class's decision — the assertion downstream
            // already reports it, and answering it here would bury it.
            //
            // Counted apart from `local`: folding it in would let a run in which the engine never
            // took a claim at all report a large, healthy-looking local count. That is the shape of
            // every silent failure this project has had.
            this.unclaimed.increment();
            return false;
        }

        Region held = context.region();
        if (held.covers(this.regionizer.dimension(), section)) {
            this.local.increment();
            return false;
        }

        Region owner = this.regionizer.regionAt(section);
        if (owner == null || owner == held) {
            // Ground the partition has never seen has no owning thread to defer to, so keeping it
            // local is both vanilla's behaviour and the only available one. Counted rather than
            // folded into `local`, because a large number here means spawns are landing outside the
            // partition entirely, which is a different fact about the run.
            this.unattributed.increment();
            return false;
        }

        this.postTo(owner, section, subject, insert, 1);
        return true;
    }

    /**
     * Records what a delivery found, and always answers {@code false} — a delivery inserts.
     * <p>
     * The overwhelmingly common case is that the ground still belongs to the delivering region, and
     * this answers within two comparisons. When it does not, the reason is in the field
     * documentation and the only useful thing to do is say so.
     */
    private boolean deliverHere(long section, long[] delivery) {
        if (section != delivery[0]) {
            // The subject is not where it was when it was posted, or something else is being spawned
            // while this delivery runs. Counted, because a teleport storm measured 19 ownership
            // violations against 18 deliveries with the retirement counter below at zero: neither
            // the ground nor the region moved, the entity did. That is exactly what a mod which adds
            // an entity and only then positions it produces, and it is the case this class was
            // originally written for.
            this.deliveredElsewhere.increment();
            return false;
        }

        RegionContext context = TickThread.currentContext();
        Region held = context == null ? null : context.region();
        if (held == null || !held.covers(this.regionizer.dimension(), section)) {
            // The ground retired between posting and delivery. Counted as unattributed, which is
            // what it is: no region owns it, so nothing can be racing for it, and inserting where
            // the message runs is both vanilla's behaviour and the only available one.
            this.unattributed.increment();
            this.groundRetiredUnderDelivery.increment();
        }

        return false;
    }

    /**
     * Hands a spawn to {@code owner}'s inbox, recording which section it is for so the delivery can
     * tell its own insert apart from any other spawn that happens while it runs.
     * <p>
     * {@code posted} is incremented here rather than at the call site, so a hand-on counts as a post
     * and the {@code posted == applied} pairing survives the retry. A shortfall between them still
     * means messages died with a region, which is the failure §2 was about.
     */
    private void postTo(Region owner, long section, T subject, Consumer<T> insert, int hop) {
        this.posted.increment();
        owner.inbox().post(() -> {
            long[] delivery = DELIVERY.get();
            long previousSection = delivery[0];
            long previousHop = delivery[1];
            delivery[0] = section;
            delivery[1] = hop;
            try {
                this.applied.increment();
                insert.accept(subject);
            } finally {
                // Restored rather than cleared: a delivery whose insert drains another inbox nests,
                // and clearing would tell the outer delivery it was never in one.
                delivery[0] = previousSection;
                delivery[1] = previousHop;
            }
        });
    }

    /**
     * {@return spawns handed to the owning region's inbox}
     * <p>
     * Read together with {@link #applied()}. The two are equal when every posted spawn was delivered;
     * a shortfall means messages died with a region that went empty, which is the failure the inbox
     * drain fix was about and the only reason it was ever found.
     */
    public long posted() {
        return this.posted.sum();
    }

    /** {@return posted spawns whose message actually ran on the owning region's thread} */
    public long applied() {
        return this.applied.sum();
    }

    /** {@return spawns that belonged to the region the caller already held} */
    public long local() {
        return this.local.sum();
    }

    /** {@return spawns on ground no region owns, which are inserted where they were requested} */
    public long unattributed() {
        return this.unattributed.sum();
    }

    /**
     * {@return spawns requested by a thread holding no claim at all}
     * <p>
     * Left to the ownership assertion rather than answered here. A large number means spawns are
     * happening outside every region phase, which is a fact about the engine's coverage and not
     * about this routing.
     */
    public long unclaimed() {
        return this.unclaimed.sum();
    }

    /** {@return inserts that were themselves the delivery of a posted spawn} */
    public long delivered() {
        return this.delivered.sum();
    }

    /**
     * {@return deliveries that arrived to find their ground had left the partition}
     * <p>
     * The explanation for the ownership violations at {@code ServerLevel.addEntity}: nine of them
     * against nine deliveries on ATM10, with every other exit at zero. Each is also counted in
     * {@link #unattributed()}, because that is what it is — ground no region owns — and this counter
     * says which door it came through.
     * <p>
     * It should track the violation count at that call site one for one. If the two ever diverge,
     * something else is reaching that assertion and this attribution has stopped being the whole
     * story.
     */
    public long groundRetiredUnderDelivery() {
        return this.groundRetiredUnderDelivery.sum();
    }

    /**
     * {@return deliveries that reached this call site about a different section than they were posted for}
     * <p>
     * Either the subject moved between posting and delivery, or something unrelated spawned while
     * the delivery ran. The first is the case this class exists for — a mod adding an entity and
     * positioning it afterwards — and it is what a teleport storm measured: 19 ownership violations
     * against 18 deliveries, with {@link #groundRetiredUnderDelivery()} at zero.
     * <p>
     * Read against {@link #delivered()}. Equal means every delivery arrived somewhere other than
     * where it was addressed, which makes the routing decision itself stale rather than the ground.
     */
    public long deliveredElsewhere() {
        return this.deliveredElsewhere.sum();
    }
}
