/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.List;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.tracking.RegionizedTrackerIndex;
import net.neoforged.neoforge.tessera.tracking.SectionWatchers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The position-keyed watcher index, and the migration that has to survive the partition changing
 * underneath it.
 *
 * <h2>Why migration is driven through the regionizer</h2>
 * Every merge and split below is caused by loading or unloading chunks, not by calling the migration
 * hooks directly. Calling them directly would test that the methods do what they say; driving them
 * through {@code ThreadedRegionizer} tests that they are <i>reached</i>, with the section-to-region
 * mapping in the state the real caller leaves it in. The difference is the whole lesson of the inbox
 * bug: the drain method was always correct, it was simply never called.
 *
 * <h2>What a failure here means</h2>
 * Not a crash. A watcher lost during a split is a player who silently stops being told about
 * entities in part of the world, and the symptom appears minutes later and nowhere near the cause.
 * That is why this exists before a single vanilla call site is touched.
 */
public class RegionizedTrackerIndexTest {
    private static ResourceKey<Level> dimension(String name) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.fromNamespaceAndPath("tessera", name));
    }

    /** Section keys are 8x8 chunks; chunk (n*8, m*8) is the origin of section (n, m). */
    private static long section(int sectionX, int sectionZ) {
        return RegionSections.asLong(sectionX, sectionZ);
    }

    private static ThreadedRegionizer regionizer(String name) {
        return new ThreadedRegionizer(dimension(name));
    }

    /** Loads the 8x8 chunks of one section — the smallest piece of ground a region can be built of. */
    private static void loadSection(ThreadedRegionizer regionizer, int sectionX, int sectionZ) {
        for (int chunkX = sectionX * 8; chunkX < sectionX * 8 + 8; chunkX++) {
            for (int chunkZ = sectionZ * 8; chunkZ < sectionZ * 8 + 8; chunkZ++) {
                regionizer.addChunk(chunkX, chunkZ);
            }
        }
    }

    // --- the structure itself ------------------------------------------------------------------

    @Test
    @DisplayName("a watcher covers the whole square around its centre")
    void addCoversTheSquare() {
        ThreadedRegionizer regionizer = regionizer("cover");
        // One contiguous area: chunks 0..31 => sections 0..3 in both axes, a single region.
        for (int cx = 0; cx <= 31; cx++) {
            for (int cz = 0; cz <= 31; cz++) {
                regionizer.addChunk(cx, cz);
            }
        }
        assertThat(regionizer.regionCount()).isEqualTo(1);

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String alice = new String("alice");

        int added = index.addWatcher(alice, section(1, 1), 1);

        assertThat(added).as("a radius of 1 is a 3x3 square").isEqualTo(9);
        assertThat(index.watchersOf(section(1, 1))).containsExactly(alice);
        assertThat(index.watchersOf(section(2, 2))).containsExactly(alice);
        assertThat(index.watchersOf(section(3, 3))).as("outside the square").isEmpty();
    }

    @Test
    @DisplayName("sections outside the partition are skipped, never adopted")
    void doesNotExtendThePartition() {
        ThreadedRegionizer regionizer = regionizer("no_adopt");
        regionizer.addChunk(0, 0);
        int before = regionizer.sectionCount();

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        // Radius 2 around the origin reaches sections the partition has never seen. Adopting them
        // would merge regions from whichever thread is moving a player, which is a structural change
        // and legal only in the global phase.
        index.addWatcher(new String("alice"), section(0, 0), 2);

        assertThat(regionizer.sectionCount())
                .as("the index must not extend the partition")
                .isEqualTo(before);
    }

    @Test
    @DisplayName("a move only touches the sections that actually changed")
    void moveTouchesOnlyTheDifference() {
        ThreadedRegionizer regionizer = regionizer("move");
        for (int cx = 0; cx <= 47; cx++) {
            for (int cz = 0; cz <= 47; cz++) {
                regionizer.addChunk(cx, cz);
            }
        }

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String alice = new String("alice");
        index.addWatcher(alice, section(2, 2), 1);

        // One section east: a 3x3 square loses its west column and gains an east one. Six of the
        // nine sections are unchanged and must not be touched — that saving is the entire reason
        // this index exists instead of a sweep.
        int changed = index.moveWatcher(alice, section(2, 2), section(3, 2), 1);

        assertThat(changed).isEqualTo(6);
        assertThat(index.watchersOf(section(1, 2))).as("left behind").isEmpty();
        assertThat(index.watchersOf(section(2, 2))).as("still covered").containsExactly(alice);
        assertThat(index.watchersOf(section(4, 2))).as("newly covered").containsExactly(alice);
    }

    @Test
    @DisplayName("a move within the same section costs nothing")
    void moveWithinASectionIsFree() {
        ThreadedRegionizer regionizer = regionizer("free");
        regionizer.addChunk(0, 0);
        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String alice = new String("alice");
        index.addWatcher(alice, section(0, 0), 0);

        assertThat(index.moveWatcher(alice, section(0, 0), section(0, 0), 0)).isZero();
    }

    @Test
    @DisplayName("removing the last watcher drops the section rather than leaving an empty set")
    void emptySectionsAreDropped() {
        SectionWatchers<String> watchers = new SectionWatchers<>();
        String alice = new String("alice");
        watchers.add(section(0, 0), alice);
        assertThat(watchers.sectionCount()).isEqualTo(1);

        // Without the drop, a server that has had a player everywhere keeps one empty set per
        // section forever, and migration iterates all of them.
        watchers.remove(section(0, 0), alice);
        assertThat(watchers.sectionCount()).isZero();
        assertThat(watchers.isEmpty()).isTrue();
    }

    // --- migration -----------------------------------------------------------------------------

    @Test
    @DisplayName("a merge folds the absorbed region's watchers into the survivor")
    void mergeCarriesWatchersAcross() {
        ThreadedRegionizer regionizer = regionizer("merge");
        // Two areas far enough apart to stay distinct: sections 0 and 4, i.e. 512 blocks.
        regionizer.addChunk(0, 0);
        regionizer.addChunk(32, 0);
        assertThat(regionizer.regionCount()).isEqualTo(2);

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String alice = new String("alice");
        String bob = new String("bob");
        index.addWatcher(alice, section(0, 0), 0);
        index.addWatcher(bob, section(4, 0), 0);

        // Bridge the gap so the two regions become one.
        for (int cx = 1; cx <= 31; cx++) {
            regionizer.addChunk(cx, 0);
        }
        assertThat(regionizer.regionCount()).as("the fixture must actually merge").isEqualTo(1);

        assertThat(index.merged()).as("the merge hook must have been reached").isPositive();
        assertThat(index.watchersOf(section(0, 0))).containsExactly(alice);
        assertThat(index.watchersOf(section(4, 0)))
                .as("the absorbed region's watchers must survive the merge")
                .containsExactly(bob);
    }

    @Test
    @DisplayName("a split hands each section's watchers to whichever region owns it afterwards")
    void splitRedistributesByPosition() {
        ThreadedRegionizer regionizer = regionizer("split");
        // One contiguous strip, chunks 0..47 along x => sections 0..5, a single region.
        for (int cx = 0; cx <= 47; cx++) {
            regionizer.addChunk(cx, 0);
        }
        assertThat(regionizer.regionCount()).isEqualTo(1);

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String west = new String("west");
        String east = new String("east");
        index.addWatcher(west, section(0, 0), 0);
        index.addWatcher(east, section(5, 0), 0);

        // Cut the middle out: chunks 16..31 are sections 2 and 3. Removing them leaves sections
        // 0..1 and 4..5, which are two sections apart and therefore two regions.
        for (int cx = 16; cx <= 31; cx++) {
            regionizer.removeChunk(cx, 0);
        }
        assertThat(regionizer.regionCount()).as("the fixture must actually split").isEqualTo(2);

        assertThat(index.splitMoves()).as("the split hook must have been reached").isPositive();

        Region westRegion = regionizer.regionAt(section(0, 0));
        Region eastRegion = regionizer.regionAt(section(5, 0));
        assertThat(westRegion).isNotSameAs(eastRegion);

        // Each watcher must have landed under the region that owns its ground, and nowhere else.
        assertThat(index.payload(westRegion).watchersOf(section(0, 0))).containsExactly(west);
        assertThat(index.payload(westRegion).watchersOf(section(5, 0))).isEmpty();
        assertThat(index.payload(eastRegion).watchersOf(section(5, 0))).containsExactly(east);
        assertThat(index.payload(eastRegion).watchersOf(section(0, 0))).isEmpty();

        // And the level-wide view still answers correctly for both.
        assertThat(index.watchersOf(section(0, 0))).containsExactly(west);
        assertThat(index.watchersOf(section(5, 0))).containsExactly(east);
    }

    @Test
    @DisplayName("a section leaving the partition takes its watchers with it")
    void retiredSectionsAreDropped() {
        ThreadedRegionizer regionizer = regionizer("retire");
        for (int cx = 0; cx <= 15; cx++) {
            regionizer.addChunk(cx, 0);
        }

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String alice = new String("alice");
        index.addWatcher(alice, section(1, 0), 0);
        assertThat(index.watchersOf(section(1, 0))).containsExactly(alice);

        // Unload section 1 entirely. Merge and split only ever move entries between live regions, so
        // without a retire hook this entry would never be reconsidered and would leak for the life
        // of the server, answering for ground that no longer exists.
        for (int cx = 8; cx <= 15; cx++) {
            regionizer.removeChunk(cx, 0);
        }

        assertThat(index.retired()).as("the retire hook must have been reached").isPositive();
        assertThat(index.watchersOf(section(1, 0))).isEmpty();
    }

    @Test
    @DisplayName("a watcher spanning two regions is held by both, and each survives the other's split")
    void watchersSpanningRegionsAreHeldByEachOwner() {
        ThreadedRegionizer regionizer = regionizer("span");
        for (int cx = 0; cx <= 47; cx++) {
            regionizer.addChunk(cx, 0);
        }

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String alice = new String("alice");
        // Radius 2 around section 3 spans sections 1..5, which will straddle the cut below.
        index.addWatcher(alice, section(3, 0), 2);

        for (int cx = 16; cx <= 31; cx++) {
            regionizer.removeChunk(cx, 0);
        }
        assertThat(regionizer.regionCount()).isEqualTo(2);

        Region west = regionizer.regionAt(section(1, 0));
        Region east = regionizer.regionAt(section(5, 0));

        // One watcher, two regions, and both halves must still answer for it — this is the case a
        // naive "move the whole payload to the new owner" implementation gets wrong.
        assertThat(index.payload(west).watchersOf(section(1, 0))).containsExactly(alice);
        assertThat(index.payload(east).watchersOf(section(5, 0))).containsExactly(alice);
        assertThat(index.watchersOf(section(1, 0))).containsExactly(alice);
        assertThat(index.watchersOf(section(5, 0))).containsExactly(alice);
    }

    @Test
    @DisplayName("split then merge returns every watcher to one payload, losing none")
    void splitThenMergeIsLossless() {
        ThreadedRegionizer regionizer = regionizer("round_trip");
        for (int cx = 0; cx <= 47; cx++) {
            regionizer.addChunk(cx, 0);
        }

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String west = new String("west");
        String east = new String("east");
        index.addWatcher(west, section(0, 0), 0);
        index.addWatcher(east, section(5, 0), 0);

        for (int cx = 16; cx <= 31; cx++) {
            regionizer.removeChunk(cx, 0);
        }
        assertThat(regionizer.regionCount()).isEqualTo(2);

        for (int cx = 16; cx <= 31; cx++) {
            regionizer.addChunk(cx, 0);
        }
        assertThat(regionizer.regionCount()).isEqualTo(1);

        // The round trip is the property worth pinning: the partition is allowed to change shape as
        // players wander, and it must not cost a watcher each time it does.
        assertThat(index.watchersOf(section(0, 0))).containsExactly(west);
        assertThat(index.watchersOf(section(5, 0))).containsExactly(east);
        assertThat(index.merged()).isPositive();
        assertThat(index.splitMoves()).isPositive();
    }

    @Test
    @DisplayName("ground that unloads takes its watchers with it, and reloading does not resurrect them")
    void reloadingGroundDoesNotResurrectWatchers() {
        ThreadedRegionizer regionizer = regionizer("resurrect");
        for (int cx = 0; cx <= 15; cx++) {
            regionizer.addChunk(cx, 0);
        }

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String alice = new String("alice");
        index.addWatcher(alice, section(1, 0), 0);

        for (int cx = 8; cx <= 15; cx++) {
            regionizer.removeChunk(cx, 0);
        }
        for (int cx = 8; cx <= 15; cx++) {
            regionizer.addChunk(cx, 0);
        }

        // The index is not a memory of who used to watch what. When ground unloads the entry is
        // retired, and bringing the ground back does not bring the watcher back — re-establishing it
        // is the tracker's job, through addWatcher, exactly as it would be for a player who
        // reconnects. Asserting the opposite is the mistake this test was written to pin down after
        // an earlier version of it assumed a watcher should survive its own ground disappearing.
        assertThat(index.watchersOf(section(1, 0)))
                .as("a retired section must come back empty, not stale")
                .isEmpty();
    }

    @Test
    @DisplayName("no watcher is lost while its own ground stays loaded, however the partition churns")
    void noWatcherIsLostWhileItsGroundRemains() {
        ThreadedRegionizer regionizer = regionizer("fuzz");
        // Sections 0..10, i.e. chunks 0..87 along x.
        for (int cx = 0; cx <= 87; cx++) {
            regionizer.addChunk(cx, 0);
        }

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        int[] watched = { 0, 2, 4, 6, 8, 10 };
        String[] watchers = new String[watched.length];
        for (int i = 0; i < watched.length; i++) {
            watchers[i] = new String("w" + watched[i]);
            index.addWatcher(watchers[i], section(watched[i], 0), 0);
        }

        // Every cut and heal happens on an ODD section, so no watcher's own ground ever leaves the
        // partition. That makes the invariant exact rather than approximate: any watcher that goes
        // missing here went missing during a merge or a split, which is the defect being hunted.
        int[] cutSections = { 3, 5, 7 };
        for (int round = 0; round < 3; round++) {
            for (int cut : cutSections) {
                for (int cx = cut * 8; cx <= cut * 8 + 7; cx++) {
                    regionizer.removeChunk(cx, 0);
                }
            }
            assertThat(regionizer.regionCount())
                    .as("three cuts must actually fragment the strip, or the round measures nothing")
                    .isGreaterThan(1);

            for (int cut : cutSections) {
                for (int cx = cut * 8; cx <= cut * 8 + 7; cx++) {
                    regionizer.addChunk(cx, 0);
                }
            }
            assertThat(regionizer.regionCount()).as("and healing must put it back together").isEqualTo(1);
        }

        for (int i = 0; i < watched.length; i++) {
            long key = section(watched[i], 0);
            Region owner = regionizer.regionAt(key);
            assertThat(owner).as("section %d never left the partition", watched[i]).isNotNull();
            assertThat(index.watchersOf(key))
                    .as("watcher on section %d must survive every merge and split", watched[i])
                    .containsExactly(watchers[i]);
            // Found through the region that owns it *now*, not the one that owned it when added.
            assertThat(index.payload(owner).watchersOf(key))
                    .as("watcher on section %d must be held by its current owner", watched[i])
                    .containsExactly(watchers[i]);
        }

        assertThat(index.merged()).as("merges must have run").isPositive();
        assertThat(index.splitMoves()).as("splits must have run").isPositive();
        assertThat(regionizer.verifyInvariants())
                .as("the partition must still be sound after all of that")
                .isZero();
    }

    // --- adoption: ground that arrives already watched -------------------------------------------
    //
    // The defect these cover was found by the tracker shadow on ATM10, on its first real comparison:
    // a player joined, the partition had not yet adopted the sections their view already covered,
    // addWatcher skipped them as it must, and nothing ever offered them again. The player kept a
    // permanent hole in their visibility. Both halves of the repair are below, because either alone
    // leaves a case open.

    @Test
    @DisplayName("ground adopted under an existing watcher arrives holding it")
    void adoptionSeedsFromWhateverAlreadyCoversTheGround() {
        ThreadedRegionizer regionizer = regionizer("adopt_seed");
        regionizer.addChunk(0, 0);

        String alice = new String("alice");
        // In production this is a chunk-tracking view. Here it is a fixed answer for one section,
        // which is what makes the callback a parameter: the index must consult it per section
        // rather than seeding everything it adopts.
        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(
                regionizer, key -> key == section(1, 0) ? List.of(alice) : List.of());

        assertThat(index.watchersOf(section(1, 0))).as("not in the partition yet").isEmpty();

        // The chunks finish loading. This is the moment the defect lived in.
        loadSection(regionizer, 1, 0);
        loadSection(regionizer, 2, 0);

        assertThat(index.watchersOf(section(1, 0)))
                .as("the section arrived under a watcher and must hold it")
                .containsExactly(alice);
        assertThat(index.watchersOf(section(2, 0)))
                .as("nobody covers this one; seeding must not invent watchers")
                .isEmpty();
        assertThat(index.seeded()).as("the seeding path must have run").isPositive();
    }

    @Test
    @DisplayName("a watcher skipped for being outside the partition lands when it is offered again")
    void aSkippedWatcherLandsOnTheNextOffer() {
        ThreadedRegionizer regionizer = regionizer("adopt_retry");
        regionizer.addChunk(0, 0);

        // No source of watchers for new ground: this index cannot seed, so the only repair left is
        // the feeder offering the section a second time.
        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String alice = new String("alice");

        // Radius 1 reaches section (1, 0), which the partition has not seen. Skipping it is correct
        // — adopting from a watcher-moving thread is the structural change that is forbidden here.
        index.addWatcher(alice, section(0, 0), 1);
        assertThat(index.watchersOf(section(1, 0))).isEmpty();

        loadSection(regionizer, 1, 0);
        assertThat(index.watchersOf(section(1, 0)))
                .as("nothing seeds it: this index has no source for new ground")
                .isEmpty();

        // The feeder re-offers every section its watcher covers, not only the newly covered ones.
        // A difference-only loop would never reach this line, which is exactly what went wrong.
        index.addWatcher(alice, section(0, 0), 1);

        assertThat(index.watchersOf(section(1, 0)))
                .as("the second offer must land now that the ground exists")
                .containsExactly(alice);
    }

    @Test
    @DisplayName("reconcile re-offers a section that was skipped, even when nothing else changed")
    void reconcileRetriesWhatWasSkipped() {
        ThreadedRegionizer regionizer = regionizer("reconcile_retry");
        loadSection(regionizer, 0, 0);

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String alice = new String("alice");

        // What a tracking view covers the moment a player joins: two sections, of which only one
        // has finished loading.
        LongSet wanted = new LongOpenHashSet(new long[] { section(0, 0), section(1, 0) });

        index.reconcileWatcher(alice, wanted);
        assertThat(index.watchersOf(section(0, 0))).containsExactly(alice);
        assertThat(index.watchersOf(section(1, 0))).as("not adopted yet, correctly skipped").isEmpty();

        loadSection(regionizer, 1, 0);

        // The view has not changed: covered and wanted are the same set. A difference-only
        // reconcile does nothing here, which is precisely how a player ends up permanently blind to
        // ground they were standing next to when they joined.
        index.reconcileWatcher(alice, wanted);

        assertThat(index.watchersOf(section(1, 0)))
                .as("the second pass must offer the section again")
                .containsExactly(alice);
    }

    @Test
    @DisplayName("reconcile still drops what the watcher no longer covers")
    void reconcileDropsWhatIsNoLongerWanted() {
        ThreadedRegionizer regionizer = regionizer("reconcile_drop");
        loadSection(regionizer, 0, 0);
        loadSection(regionizer, 1, 0);

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String alice = new String("alice");

        LongSet both = new LongOpenHashSet(new long[] { section(0, 0), section(1, 0) });
        index.reconcileWatcher(alice, both);

        // Being thorough about additions must not make removals sloppy: a watcher left on ground it
        // can no longer see is the surplus half of the divergence, and it costs bandwidth on every
        // update sent for ground nobody is looking at.
        index.reconcileWatcher(alice, LongSet.of(section(0, 0)));

        assertThat(index.watchersOf(section(0, 0))).containsExactly(alice);
        assertThat(index.watchersOf(section(1, 0))).isEmpty();
    }

    // --- the reverse index -----------------------------------------------------------------------
    //
    // Removal used to be driven from a record the caller kept beside the index. Two defects came out
    // of that within an hour on ATM10 — a section the record did not know about could never be
    // removed, and the write that would have taught it ran from a region worker into a HashMap. The
    // index answers "where does this watcher watch" itself now, and these hold it to that.

    @Test
    @DisplayName("a watcher seeded on adoption is removable, though nothing told the caller about it")
    void seededSectionsAreRemovable() {
        ThreadedRegionizer regionizer = regionizer("reverse_seeded");
        loadSection(regionizer, 0, 0);

        String alice = new String("alice");
        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(
                regionizer, key -> key == section(1, 0) ? List.of(alice) : List.of());

        index.reconcileWatcher(alice, LongSet.of(section(0, 0)));
        loadSection(regionizer, 1, 0);  // arrives seeded; no caller ever asked for it

        assertThat(index.watchersOf(section(1, 0))).containsExactly(alice);

        // The watcher moves somewhere that covers neither. A reconcile driven by what the caller
        // remembered would leave the seeded section behind for as long as the watcher lived.
        loadSection(regionizer, 5, 0);
        index.reconcileWatcher(alice, LongSet.of(section(5, 0)));

        assertThat(index.watchersOf(section(1, 0))).as("seeded, and still removable").isEmpty();
        assertThat(index.watchersOf(section(0, 0))).isEmpty();
        assertThat(index.watchersOf(section(5, 0))).containsExactly(alice);
    }

    @Test
    @DisplayName("removal reaches a watcher's sections in every region it spans")
    void reconcileSpansRegions() {
        ThreadedRegionizer regionizer = regionizer("reverse_spans");
        loadSection(regionizer, 0, 0);
        loadSection(regionizer, 10, 0);
        assertThat(regionizer.regionCount()).as("two islands, two regions").isEqualTo(2);

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String alice = new String("alice");
        index.reconcileWatcher(alice, new LongOpenHashSet(new long[] { section(0, 0), section(10, 0) }));

        assertThat(index.watchersOf(section(0, 0))).containsExactly(alice);
        assertThat(index.watchersOf(section(10, 0))).containsExactly(alice);

        // Dropping one of them must not need the caller to know which region held it.
        index.reconcileWatcher(alice, LongSet.of(section(10, 0)));

        assertThat(index.watchersOf(section(0, 0))).isEmpty();
        assertThat(index.watchersOf(section(10, 0))).containsExactly(alice);
    }

    @Test
    @DisplayName("both directions still agree after every migration the regionizer can perform")
    void bothDirectionsSurviveMigration() {
        ThreadedRegionizer regionizer = regionizer("reverse_migration");
        for (int sx = 0; sx <= 4; sx++) {
            loadSection(regionizer, sx, 0);
        }
        assertThat(regionizer.regionCount()).isEqualTo(1);

        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(regionizer);
        String[] watchers = { new String("a"), new String("b"), new String("c") };
        for (int i = 0; i < watchers.length; i++) {
            index.addWatcher(watchers[i], section(i, 0), 1);
        }

        // Split the middle out, put it back, then retire an end entirely. A reverse map that is
        // maintained in five of the six mutators looks correct until exactly one of these runs.
        for (int round = 0; round < 3; round++) {
            unloadSection(regionizer, 2, 0);
            assertThat(regionizer.regionCount()).as("cutting the middle must split it").isGreaterThan(1);
            assertConsistent(regionizer, index);

            loadSection(regionizer, 2, 0);
            assertThat(regionizer.regionCount()).as("and restoring it must heal").isEqualTo(1);
            assertConsistent(regionizer, index);
        }

        unloadSection(regionizer, 0, 0);
        assertConsistent(regionizer, index);

        assertThat(index.merged()).as("merges must have run").isPositive();
        assertThat(index.splitMoves()).as("splits must have moved watchers").isPositive();
        assertThat(regionizer.verifyInvariants()).isZero();
    }

    private static void assertConsistent(ThreadedRegionizer regionizer, RegionizedTrackerIndex<String> index) {
        for (Region region : regionizer.regions()) {
            assertThat(index.payload(region).inconsistency())
                    .as("bySection and byWatcher must agree in %s", region)
                    .isNull();
        }
    }

    /** Unloads the 8x8 chunks of one section. */
    private static void unloadSection(ThreadedRegionizer regionizer, int sectionX, int sectionZ) {
        for (int chunkX = sectionX * 8; chunkX < sectionX * 8 + 8; chunkX++) {
            for (int chunkZ = sectionZ * 8; chunkZ < sectionZ * 8 + 8; chunkZ++) {
                regionizer.removeChunk(chunkX, chunkZ);
            }
        }
    }
}
