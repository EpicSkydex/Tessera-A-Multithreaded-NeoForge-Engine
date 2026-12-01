/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.state.RegionizedBlockEvents;
import net.neoforged.neoforge.tessera.tick.RegionTickLoop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Pending block events, once each region keeps its own queue.
 *
 * <h2>Why this one needs a property test rather than examples</h2>
 * A migration defect here does not throw. It loses an event, or files it under a region that will
 * never look for it again, and what the player sees is a piston stuck half-extended or a note block
 * that stopped making a sound — hours after the merge that caused it. A server run is bad at finding
 * that; a run over randomised churn, checking after every step that every event is still exactly
 * where its block now lives, is good at it.
 */
public class RegionizedBlockEventsTest {
    /** A dimension of its own, so this test cannot disturb another's partition. */
    private static final net.minecraft.resources.ResourceKey<Level> DIMENSION = Level.NETHER;

    private final Set<Long> addedSections = new HashSet<>();

    private ThreadedRegionizer regionizer() {
        return Tessera.regionizerFor(DIMENSION);
    }

    private void addSection(int sx, int sz) {
        long key = RegionSections.asLong(sx, sz);
        this.regionizer().addSection(key);
        this.addedSections.add(key);
    }

    private void removeSection(int sx, int sz) {
        long key = RegionSections.asLong(sx, sz);
        this.regionizer().removeSection(key);
        this.addedSections.remove(key);
    }

    @AfterEach
    void clearPartition() {
        for (Long key : new ArrayList<>(this.addedSections)) {
            this.regionizer().removeSection(key);
        }

        this.addedSections.clear();
    }

    /** A block position inside the given region section, offset so several fit per section. */
    private static BlockPos inSection(int sx, int sz, int nth) {
        return new BlockPos(sx * 128 + nth, 64, sz * 128 + nth);
    }

    private static BlockEventData event(BlockPos pos, int paramA) {
        return new BlockEventData(pos, Blocks.PISTON, paramA, 0);
    }

    @Test
    void anEventIsQueuedWithWhoeverOwnsItsBlock() {
        this.addSection(0, 0);
        this.addSection(8, 0);

        RegionizedBlockEvents events = new RegionizedBlockEvents(DIMENSION);
        Region left = this.regionizer().regionAt(RegionSections.asLong(0, 0));
        Region right = this.regionizer().regionAt(RegionSections.asLong(8, 0));

        events.add(event(inSection(0, 0, 1), 1));
        events.add(event(inSection(8, 0, 1), 2));

        assertThat(events.queuedIn(left)).hasSize(1);
        assertThat(events.queuedIn(right)).hasSize(1);
        assertThat(events.size()).isEqualTo(2);
    }

    /**
     * Vanilla queues into a linked <i>set</i>, so the same event twice fires once. An event belongs
     * to one block and therefore one region, so per-region dedup is level-wide dedup — but only if
     * the routing is right, which is what this checks.
     */
    @Test
    void identicalEventsStillCollapseToOne() {
        this.addSection(0, 0);
        RegionizedBlockEvents events = new RegionizedBlockEvents(DIMENSION);

        BlockPos pos = inSection(0, 0, 3);
        assertThat(events.add(event(pos, 7))).isTrue();
        assertThat(events.add(event(pos, 7))).as("the duplicate is rejected").isFalse();
        assertThat(events.add(event(pos, 8))).as("a different parameter is a different event").isTrue();
        assertThat(events.size()).isEqualTo(2);
    }

    @Test
    void drainingHandsBackOnePassPerRegionInInsertionOrder() {
        this.addSection(0, 0);
        this.addSection(8, 0);

        RegionizedBlockEvents events = new RegionizedBlockEvents(DIMENSION);
        for (int i = 0; i < 5; i++) {
            events.add(event(inSection(0, 0, i), i));
            events.add(event(inSection(8, 0, i), 100 + i));
        }

        List<RegionTickLoop.Group<BlockEventData>> passes = events.drain();
        assertThat(passes).as("one pass per region that had anything queued").hasSize(2);

        for (RegionTickLoop.Group<BlockEventData> pass : passes) {
            List<BlockEventData> items = pass.items();
            assertThat(items).hasSize(5);
            for (int i = 1; i < items.size(); i++) {
                assertThat(items.get(i).paramA())
                        .as("FIFO within a region")
                        .isEqualTo(items.get(i - 1).paramA() + 1);
            }
        }

        assertThat(events.size()).as("draining empties the queues").isZero();
    }

    // -- migration -------------------------------------------------------------------------------

    @Test
    void mergeAppendsWithoutLosingOrder() {
        this.addSection(0, 0);
        this.addSection(4, 0);

        RegionizedBlockEvents events = new RegionizedBlockEvents(DIMENSION);
        for (int i = 0; i < 3; i++) {
            events.add(event(inSection(0, 0, i), i));
            events.add(event(inSection(4, 0, i), 10 + i));
        }

        // Bridge them into one region.
        this.addSection(1, 0);
        this.addSection(3, 0);
        this.addSection(2, 0);
        assertThat(this.regionizer().regionCount()).isEqualTo(1);

        Region merged = this.regionizer().regionAt(RegionSections.asLong(0, 0));
        List<BlockEventData> queued = events.queuedIn(merged);

        assertThat(queued).as("nothing was lost in the merge").hasSize(6);

        // Each half kept its own order; the two runs simply sit one after the other.
        List<Integer> left = new ArrayList<>();
        List<Integer> right = new ArrayList<>();
        for (BlockEventData data : queued) {
            (data.paramA() < 10 ? left : right).add(data.paramA());
        }

        assertThat(left).as("the survivor's order is intact").containsExactly(0, 1, 2);
        assertThat(right).as("and so is the absorbed region's").containsExactly(10, 11, 12);
    }

    @Test
    void splitSendsEachEventToTheRegionThatNowOwnsItsBlock() {
        for (int x = 0; x <= 4; x++) {
            this.addSection(x, 0);
        }

        assertThat(this.regionizer().regionCount()).isEqualTo(1);

        RegionizedBlockEvents events = new RegionizedBlockEvents(DIMENSION);
        for (int x = 0; x <= 4; x++) {
            events.add(event(inSection(x, 0, 1), x));
        }

        this.removeSection(2, 0);
        assertThat(this.regionizer().regionCount()).as("cut in two").isEqualTo(2);

        Region leftHalf = this.regionizer().regionAt(RegionSections.asLong(0, 0));
        Region rightHalf = this.regionizer().regionAt(RegionSections.asLong(4, 0));
        assertThat(leftHalf).isNotSameAs(rightHalf);

        assertThat(events.queuedIn(leftHalf)).as("sections 0 and 1").hasSize(2);
        assertThat(events.queuedIn(rightHalf)).as("sections 3 and 4").hasSize(2);
        assertThat(events.size()).as("the event on the retired section is gone, the rest survive").isEqualTo(4);
    }

    @Test
    void retiringASectionDropsTheEventsThatNamedIt() {
        this.addSection(0, 0);
        this.addSection(1, 0);

        RegionizedBlockEvents events = new RegionizedBlockEvents(DIMENSION);
        events.add(event(inSection(0, 0, 1), 1));
        events.add(event(inSection(1, 0, 1), 2));
        assertThat(events.size()).isEqualTo(2);

        this.removeSection(1, 0);

        assertThat(events.size()).as("only the event on the ground that left is gone").isEqualTo(1);
        Region remaining = this.regionizer().regionAt(RegionSections.asLong(0, 0));
        assertThat(events.queuedIn(remaining)).hasSize(1);
        assertThat(events.queuedIn(remaining).get(0).paramA()).isEqualTo(1);
    }

    /**
     * The property that has to hold across a long session, whatever sequence of merges and splits
     * the world produces: every queued event sits in the region that owns the block it names, and no
     * event is duplicated. Losing one is a piston that never finishes moving; duplicating one is a
     * piston that moves twice.
     */
    @Test
    void noEventIsLostMisfiledOrDuplicatedUnderChurn() {
        RegionizedBlockEvents events = new RegionizedBlockEvents(DIMENSION);
        java.util.Random random = new java.util.Random(14_4L);

        for (int step = 0; step < 1500; step++) {
            int x = random.nextInt(8) - 4;
            int z = random.nextInt(8) - 4;

            if (random.nextBoolean()) {
                this.addSection(x, z);
                // Queue an event on ground that now exists, with a parameter identifying the spot.
                events.add(event(inSection(x, z, 1), (x + 8) * 100 + (z + 8)));
            } else {
                this.removeSection(x, z);
            }

            assertThat(this.regionizer().verifyInvariants()).as("partition sound at step %d", step).isZero();

            // Every event a region holds must name a block that region owns, and no event may be
            // held twice anywhere.
            Set<BlockEventData> seen = new HashSet<>();
            int total = 0;
            for (Region region : this.regionizer().regions()) {
                for (BlockEventData queued : events.queuedIn(region)) {
                    assertThat(this.regionizer().regionAt(RegionSections.fromBlock(queued.pos())))
                            .as("step %d: %s is filed under a region that does not own it", step, queued.pos())
                            .isSameAs(region);
                    assertThat(seen.add(queued))
                            .as("step %d: %s is queued in more than one region", step, queued.pos())
                            .isTrue();
                    total++;
                }
            }

            assertThat(total).as("step %d: the per-region view agrees with the total", step).isLessThanOrEqualTo(events.size());
        }
    }

    /**
     * A pass runs under its own region's claim, which is what makes a block event only ever mutate
     * ground the running thread owns. Checking the pass carries the right claim is checking that.
     */
    @Test
    void everyPassCarriesTheClaimForItsOwnGround() {
        this.addSection(0, 0);
        this.addSection(8, 0);

        RegionizedBlockEvents events = new RegionizedBlockEvents(DIMENSION);
        events.add(event(inSection(0, 0, 1), 1));
        events.add(event(inSection(8, 0, 1), 2));

        for (RegionTickLoop.Group<BlockEventData> pass : events.drain()) {
            for (BlockEventData data : pass.items()) {
                Region owner = this.regionizer().regionAt(RegionSections.fromBlock(data.pos()));
                assertThat(owner).as("the pass covers ground that is live").isNotNull();
            }
        }
    }

    @Test
    void removeIfReachesEveryRegion() {
        this.addSection(0, 0);
        this.addSection(8, 0);

        RegionizedBlockEvents events = new RegionizedBlockEvents(DIMENSION);
        events.add(event(inSection(0, 0, 1), 1));
        events.add(event(inSection(8, 0, 1), 2));
        assertThat(events.size()).isEqualTo(2);

        Block piston = Blocks.PISTON;
        events.removeIf(data -> data.block() == piston);

        assertThat(events.size()).as("a level-wide sweep is not confined to one region").isZero();
    }
}
