/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.List;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.tracking.RegionizedTrackerIndex;
import net.neoforged.neoforge.tessera.tracking.TrackerShadow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The scenario that drives {@code merged} and {@code splitMoves} on a running server, and the three
 * near-misses that do not.
 *
 * <h2>Why this exists beside {@link RegionizedTrackerIndexTest}</h2>
 * That class drives the partition by naming sections. It proves the migration hooks are correct and
 * reached. It cannot prove that any arrangement a person can build <i>in the world</i> reaches them,
 * because it never models the thing that decides which sections exist: <b>chunk tickets</b>.
 * <p>
 * Both migration counters have been zero on every server run so far — not because the mechanism is
 * missing, but because every attempted arrangement produced retirement instead of migration. Three
 * attempts failed against a partition that could not shrink at all; the attempts after that failed
 * against ticket arithmetic nobody had written down. This class writes it down, so the arrangement
 * can be checked before a server is started rather than after ninety minutes of one.
 *
 * <h2>The ticket model, and where each number comes from</h2>
 * <ul>
 * <li>A {@code /forceload}ed chunk gets a {@code FORCED} ticket at level 31
 * ({@code ChunkMap.FORCED_TICKET_LEVEL}). Ticket levels propagate outwards by one per chunk
 * over the 3x3 neighbourhood ({@code ChunkTracker}), so Chebyshev distance d has level
 * {@code 31 + d}, and {@code FULL} needs {@code <= 33}. <b>A forceload therefore keeps a 5x5
 * block of chunks loaded, not one.</b></li>
 * <li>A player gets a {@code PLAYER} ticket at level 31 on every chunk within {@code view-distance}
 * of them ({@code DistanceManager.PlayerTicketTracker}, also Chebyshev), and the same
 * propagation adds two more. <b>A player keeps {@code view-distance + 2} chunks loaded in every
 * direction.</b></li>
 * <li>A section leaves the partition only when its <b>last</b> chunk does
 * ({@code ThreadedRegionizer.chunksPerSection}).</li>
 * </ul>
 *
 * The second bullet is the one that has cost the most time: answering {@code execute if loaded} with
 * "no" is a statement about one chunk, and the section it sits in can still be held by four of its
 * neighbours.
 *
 * <h2>The arrangement</h2>
 * Two force-loaded blocks joined by a three-section bridge, with the player parked in the smaller of
 * the two. Every force-loaded section holds <b>exactly one</b> chunk, at its local (4, 4), so its
 * 5x5 halo is contained by the section that owns it and no halo ever reaches over a section border.
 * That last detail is not decoration: {@link #aSolidBridgeReleasesNothing()} is the same arrangement
 * with the bridge force-loaded solid, and it releases nothing at all.
 */
public class SplitMigrationCorridorTest {
    // --- the world, in sections ------------------------------------------------------------------
    //
    //    X:  491 492 493 494 495 | 496  497  498 | 499 500 501 502
    //        +-------------------+  B1   B2   B3  +---------------+
    //  502   | A   A   A   A   A |                | H   H   H   H |
    //  501   | A   A   A   A   A |                | H   H   H   H |
    //  500   | A   A   A   A   A |--o----o----o---| H   H   H   H |   player in (500, 500)
    //  499   | A   A   A   A   A |                | H   H   H   H |
    //  498   | A   A   A   A   A |                +---------------+
    //        +-------------------+          H = the player's own loading halo, never force-loaded
    private static final int SECTION_CHUNKS = 1 << RegionSections.SHIFT;

    private static final int ANCHOR_MIN_X = 491;
    private static final int ANCHOR_MAX_X = 495;
    private static final int ANCHOR_MIN_Z = 498;
    private static final int ANCHOR_MAX_Z = 502;

    private static final int BRIDGE_WEST = 496;
    private static final int BRIDGE_MIDDLE = 497;
    private static final int BRIDGE_EAST = 498;
    private static final int BRIDGE_Z = 500;

    private static final int PLAYER_SECTION_X = 500;
    private static final int PLAYER_SECTION_Z = 500;

    /** {@code server.properties} in the sandbox. Both halos below are derived from it. */
    private static final int VIEW_DISTANCE = 10;

    /** Chunks a player keeps loaded in every direction: the ticket radius plus two of propagation. */
    private static final int PLAYER_HALO = VIEW_DISTANCE + 2;

    /** Chunks a force-loaded chunk keeps loaded in every direction. Level 31 to 33 is two steps. */
    private static final int FORCELOAD_HALO = 2;

    /**
     * How far a {@code ChunkHolder} outlives {@code FULL}, in chunks.
     * <p>
     * Read off {@link ChunkLevel} rather than written down. The first version of this test hard-coded
     * eight, from the generation pyramid's {@code STRUCTURE_STARTS} requirement, and predicted that
     * releasing the whole bridge would retire one section. The server released none. Deriving it is
     * the difference between a model that agrees with the game and one that agrees with my reading of
     * the game — and the second kind is what three failed scenarios were built on.
     */
    private static final int HOLDER_HALO_EXTRA = ChunkLevel.MAX_LEVEL - ChunkLevel.byStatus(FullChunkStatus.FULL);

    /**
     * When a chunk stops counting towards the partition.
     *
     * <h2>Why this is a parameter and not a constant</h2>
     * Because it was, in effect, two different constants. The partition admitted ground on the
     * {@code FULL} transition and released it when the {@code ChunkHolder} was dropped, and those are
     * ten chunks apart. Measured on ATM10 with three force-loaded sections in a row and the middle
     * one released: all 24 chunks across the bridge answered {@code execute if loaded} with
     * <i>Test failed</i>, and the partition released none of them — {@code sectionsRemoved}
     * unchanged, {@code liveChunks} unchanged.
     * <p>
     * {@link #WHEN_HOLDER_DROPS} reproduces that. {@link #NOT_FULL} is what the engine does now.
     */
    private enum Release {
        /** The fix: membership follows full status, in both directions, through one predicate. */
        NOT_FULL(0),
        /** Before the fix: the holder survives {@code FULL} by the generation radius. */
        WHEN_HOLDER_DROPS(HOLDER_HALO_EXTRA);

        private final int extraReach;

        Release(int extraReach) {
            this.extraReach = extraReach;
        }
    }

    private static ResourceKey<Level> dimension(String name) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.fromNamespaceAndPath("tessera", name));
    }

    private static long section(int sectionX, int sectionZ) {
        return RegionSections.asLong(sectionX, sectionZ);
    }

    /**
     * {@return the chunk at local (4, 4) of {@code sectionCoordinate}}
     * <p>
     * The one place a single force-loaded chunk can sit with its whole 5x5 halo inside its own
     * section: local 4 minus 2 is 2, plus 2 is 6, and a section runs 0..7. In world coordinates this
     * is block {@code 128 * section + 64}, which is what the {@code /forceload} lines use.
     */
    private static int centreChunk(int sectionCoordinate) {
        return (sectionCoordinate << RegionSections.SHIFT) + 4;
    }

    /**
     * What the chunk map holds, derived from tickets rather than asserted.
     * <p>
     * Every test below states which chunks are force-loaded and where the player stands, and this
     * turns that into the {@code addChunk}/{@code removeChunk} calls a real server would make. The
     * regionizer is never told about a section directly — that is the same discipline as
     * {@link RegionizedTrackerIndexTest}, one level lower down.
     */
    private static final class Ground {
        private final Release release;
        private final LongSet forced = new LongOpenHashSet();
        private final LongSet players = new LongOpenHashSet();
        private LongSet live = new LongOpenHashSet();

        Ground(Release release) {
            this.release = release;
        }

        void forceload(int chunkX, int chunkZ) {
            this.forced.add(ChunkPos.asLong(chunkX, chunkZ));
        }

        void forceloadSectionCentre(int sectionX, int sectionZ) {
            this.forceload(centreChunk(sectionX), centreChunk(sectionZ));
        }

        /** Every chunk of a section, which is what {@code /forceload add <corner> <corner>} does. */
        void forceloadWholeSection(int sectionX, int sectionZ) {
            for (int chunkX = sectionX << RegionSections.SHIFT; chunkX < (sectionX + 1) << RegionSections.SHIFT; chunkX++) {
                for (int chunkZ = sectionZ << RegionSections.SHIFT; chunkZ < (sectionZ + 1) << RegionSections.SHIFT; chunkZ++) {
                    this.forceload(chunkX, chunkZ);
                }
            }
        }

        void releaseSectionCentre(int sectionX, int sectionZ) {
            this.forced.remove(ChunkPos.asLong(centreChunk(sectionX), centreChunk(sectionZ)));
        }

        void releaseWholeSection(int sectionX, int sectionZ) {
            for (int chunkX = sectionX << RegionSections.SHIFT; chunkX < (sectionX + 1) << RegionSections.SHIFT; chunkX++) {
                for (int chunkZ = sectionZ << RegionSections.SHIFT; chunkZ < (sectionZ + 1) << RegionSections.SHIFT; chunkZ++) {
                    this.forced.remove(ChunkPos.asLong(chunkX, chunkZ));
                }
            }
        }

        void park(int chunkX, int chunkZ) {
            this.players.add(ChunkPos.asLong(chunkX, chunkZ));
        }

        /** {@return the chunks that are {@code FULL}, which is what the partition may admit} */
        private LongSet full() {
            return this.reach(0);
        }

        /**
         * {@return the chunks a live one is still allowed to be, given the release rule}
         * <p>
         * Under {@link Release#NOT_FULL} this is the same set as {@link #full()}. Under
         * {@link Release#WHEN_HOLDER_DROPS} it is wider by the generation radius, which is what lets
         * a released section keep every one of its chunks because a neighbour is eight away.
         */
        private LongSet retained() {
            return this.reach(this.release.extraReach);
        }

        private LongSet reach(int extra) {
            LongSet reached = new LongOpenHashSet();
            for (LongIterator iterator = this.forced.iterator(); iterator.hasNext();) {
                halo(reached, iterator.nextLong(), FORCELOAD_HALO + extra);
            }
            for (LongIterator iterator = this.players.iterator(); iterator.hasNext();) {
                halo(reached, iterator.nextLong(), PLAYER_HALO + extra);
            }
            return reached;
        }

        private static void halo(LongSet into, long chunk, int radius) {
            int x = ChunkPos.getX(chunk);
            int z = ChunkPos.getZ(chunk);
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    into.add(ChunkPos.asLong(x + dx, z + dz));
                }
            }
        }

        /** Brings the partition in line with the tickets. {@return how many chunks changed state} */
        int settle(ThreadedRegionizer regionizer) {
            // Admission and retention are asked separately on purpose: a chunk is admitted when it
            // becomes FULL and dropped when it fails the release rule, and the gap between those two
            // predicates is the defect this class exists to pin down.
            LongSet full = this.full();
            LongSet retained = this.retained();

            LongArrayList gone = new LongArrayList();
            for (LongIterator iterator = this.live.iterator(); iterator.hasNext();) {
                long chunk = iterator.nextLong();
                if (!retained.contains(chunk)) {
                    gone.add(chunk);
                }
            }

            LongArrayList arrived = new LongArrayList();
            for (LongIterator iterator = full.iterator(); iterator.hasNext();) {
                long chunk = iterator.nextLong();
                if (!this.live.contains(chunk)) {
                    arrived.add(chunk);
                }
            }

            // Sorted so a run is reproducible. Order decides which transient regions form while an
            // area loads, and an unstable order would make the migration counters flap between runs
            // for reasons that have nothing to do with the code under test.
            gone.sort(null);
            arrived.sort(null);

            for (LongIterator iterator = gone.iterator(); iterator.hasNext();) {
                long chunk = iterator.nextLong();
                regionizer.removeChunk(ChunkPos.getX(chunk), ChunkPos.getZ(chunk));
            }
            for (LongIterator iterator = arrived.iterator(); iterator.hasNext();) {
                long chunk = iterator.nextLong();
                regionizer.addChunk(ChunkPos.getX(chunk), ChunkPos.getZ(chunk));
            }

            this.live.removeAll(new LongOpenHashSet(gone));
            this.live.addAll(new LongOpenHashSet(arrived));
            return gone.size() + arrived.size();
        }

        int liveChunks() {
            return this.live.size();
        }
    }

    /**
     * {@return the sections a player standing on {@code (chunkX, chunkZ)} watches}
     * <p>
     * Through {@link TrackerShadow#sectionsOf} and a real {@link ChunkTrackingView}, not a
     * re-derivation. The production feeder and the shadow's oracle both go through that one method
     * for exactly the reason a third copy here would be wrong: two predicates for one question is a
     * divergence generator, and the shadow has already caught that mistake once.
     */
    private static LongSet watchedSections(int chunkX, int chunkZ) {
        return TrackerShadow.sectionsOf(ChunkTrackingView.of(new ChunkPos(chunkX, chunkZ), VIEW_DISTANCE));
    }

    private static void buildAnchor(Ground ground, int minX, int maxX, int minZ, int maxZ) {
        for (int sectionX = minX; sectionX <= maxX; sectionX++) {
            for (int sectionZ = minZ; sectionZ <= maxZ; sectionZ++) {
                ground.forceloadSectionCentre(sectionX, sectionZ);
            }
        }
    }

    private static int sectionsIn(ThreadedRegionizer regionizer, long anySectionOfIt) {
        Region region = regionizer.regionAt(anySectionOfIt);
        return region == null ? 0 : region.sectionCount();
    }

    // --- the arrangement that is supposed to work -------------------------------------------------

    @Test
    @DisplayName("the corridor moves watched ground between living regions, in both directions")
    void theCorridorDrivesBothMigrationPaths() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(dimension("corridor"));
        Ground ground = new Ground(Release.NOT_FULL);

        // 1. The anchor and the two outer bridge sections, headless. No player yet.
        buildAnchor(ground, ANCHOR_MIN_X, ANCHOR_MAX_X, ANCHOR_MIN_Z, ANCHOR_MAX_Z);
        ground.forceloadSectionCentre(BRIDGE_WEST, BRIDGE_Z);
        ground.forceloadSectionCentre(BRIDGE_EAST, BRIDGE_Z);
        ground.settle(regionizer);

        assertThat(ground.liveChunks())
                .as("27 force-loaded chunks, each holding a 5x5 halo inside its own section")
                .isEqualTo(27 * 25);
        assertThat(regionizer.sectionCount()).isEqualTo(27);
        assertThat(regionizer.regionCount())
                .as("anchor plus the west bridge section, and the east bridge section on its own")
                .isEqualTo(2);
        assertThat(sectionsIn(regionizer, section(BRIDGE_EAST, BRIDGE_Z)))
                .as("the far side of the gap is alone until the player arrives")
                .isEqualTo(1);

        // 2. The player parks. Their own tickets are the entire smaller block; nothing there is
        //    force-loaded, which is why it can never hold the bridge open.
        int playerChunkX = centreChunk(PLAYER_SECTION_X);
        int playerChunkZ = centreChunk(PLAYER_SECTION_Z);
        LongSet watched = watchedSections(playerChunkX, playerChunkZ);

        assertThat(watched)
                .as("a view distance of %d centred on local (4, 4) covers a 3x3 block of sections", VIEW_DISTANCE)
                .hasSize(9);
        assertThat(watched.contains(section(BRIDGE_EAST, BRIDGE_Z)))
                .as("the bridge must stay unwatched, or its section would migrate too and the count would not be 9")
                .isFalse();

        String player = new String("EpicSkydex");
        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(
                regionizer, key -> watched.contains(key) ? List.of(player) : List.of());

        ground.park(playerChunkX, playerChunkZ);
        ground.settle(regionizer);
        index.reconcileWatcher(player, watched);

        assertThat(regionizer.sectionCount())
                .as("the player's halo is 25x25 chunks, which is 4x4 sections")
                .isEqualTo(27 + 16);
        assertThat(regionizer.regionCount()).isEqualTo(2);

        int anchorSide = sectionsIn(regionizer, section(ANCHOR_MIN_X, ANCHOR_MIN_Z));
        int playerSide = sectionsIn(regionizer, section(PLAYER_SECTION_X, PLAYER_SECTION_Z));
        assertThat(anchorSide).as("anchor plus the west bridge section").isEqualTo(26);
        assertThat(playerSide).as("the halo plus the east bridge section").isEqualTo(17);
        assertThat(anchorSide)
                .as("the player must be in the smaller block, or the split leaves their ground where it is")
                .isGreaterThan(playerSide);

        long mergedBefore = index.merged();
        long splitMovesBefore = index.splitMoves();
        long retiredBefore = index.retired();

        // 3. Close the gap. The two regions become one, and the smaller — the player's — is the one
        //    absorbed, so its watcher payload is what moves.
        ground.forceloadSectionCentre(BRIDGE_MIDDLE, BRIDGE_Z);
        int changedOnMerge = ground.settle(regionizer);

        assertThat(changedOnMerge).as("one force-loaded chunk, one 5x5 halo").isEqualTo(25);
        assertThat(regionizer.regionCount()).as("the gap is closed").isEqualTo(1);
        assertThat(regionizer.sectionCount()).isEqualTo(44);
        assertThat(index.merged() - mergedBefore)
                .as("every watched section of the absorbed region is folded into the survivor")
                .isEqualTo(9);
        assertThat(index.splitMoves()).as("a merge is not a split").isEqualTo(splitMovesBefore);

        // 4. Open it again. This is the measurement the whole arrangement exists for.
        ground.releaseSectionCentre(BRIDGE_MIDDLE, BRIDGE_Z);
        int changedOnSplit = ground.settle(regionizer);

        assertThat(changedOnSplit)
                .as("all 25 chunks of the middle section go; nothing else is holding them")
                .isEqualTo(25);
        assertThat(regionizer.regionCount()).as("and the region is two again").isEqualTo(2);
        assertThat(regionizer.sectionCount()).isEqualTo(43);

        assertThat(index.splitMoves() - splitMovesBefore)
                .as("the nine watched sections are handed to the new region")
                .isEqualTo(9);
        assertThat(index.retired() - retiredBefore)
                .as("exactly one section left the partition, and it is the one that was released — "
                        + "retirement of nine would mean the watched ground unloaded instead of migrating")
                .isEqualTo(1);
        assertThat(index.orphaned()).as("nothing was watched and homeless at once").isZero();

        // The point of the whole exercise: the watcher is still answered for, from the region that
        // owns their ground now rather than the one that owned it when they parked.
        Region playerRegion = regionizer.regionAt(section(PLAYER_SECTION_X, PLAYER_SECTION_Z));
        Region anchorRegion = regionizer.regionAt(section(ANCHOR_MIN_X, ANCHOR_MIN_Z));
        assertThat(playerRegion).isNotSameAs(anchorRegion);
        for (LongIterator iterator = watched.iterator(); iterator.hasNext();) {
            long key = iterator.nextLong();
            assertThat(index.watchersOf(key))
                    .as("watcher on %s must survive the split", RegionSections.toString(key))
                    .containsExactly(player);
            assertThat(index.payload(playerRegion).watchersOf(key))
                    .as("and be held by %s, the region that owns it now", playerRegion)
                    .containsExactly(player);
            assertThat(index.payload(anchorRegion).watchersOf(key))
                    .as("and by nobody else")
                    .isEmpty();
        }

        assertThat(regionizer.verifyInvariants()).isZero();
    }

    // --- the constants the model rests on ---------------------------------------------------------

    @Test
    @DisplayName("the ticket arithmetic this model rests on is vanilla's, not a reading of it")
    void theTicketArithmeticIsVanillas() {
        assertThat(net.minecraft.server.level.ChunkMap.FORCED_TICKET_LEVEL)
                .as("a forceload's ticket level; FULL is 33, so its loaded halo is the difference")
                .isEqualTo(ChunkLevel.byStatus(FullChunkStatus.ENTITY_TICKING));
        assertThat(ChunkLevel.byStatus(FullChunkStatus.FULL) - net.minecraft.server.level.ChunkMap.FORCED_TICKET_LEVEL)
                .isEqualTo(FORCELOAD_HALO);

        // The one that decides whether any bridge arrangement can work at all. A holder outliving
        // FULL by more than a section's width means a section between two live neighbours can never
        // reach zero chunks, whatever is force-loaded where.
        // 11 on 1.21.1, against a section width of 8. Pinned as the inequality rather than the
        // number: the number is Mojang's to change, the consequence is what this project has to
        // notice. If a version ever makes it smaller than a section, a bridge cut becomes possible
        // again and the note in releaseChunk stops being true.
        assertThat(HOLDER_HALO_EXTRA)
                .as("holder reach past FULL, in chunks, against a section width of %d", SECTION_CHUNKS)
                .isGreaterThan(SECTION_CHUNKS);
    }

    // --- the near-misses ---------------------------------------------------------------------------

    @Test
    @DisplayName("releasing on the holder rather than on full status retires nothing at all")
    void releasingOnTheHolderRetiresNothing() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(dimension("holder_release"));
        Ground ground = new Ground(Release.WHEN_HOLDER_DROPS);

        buildAnchor(ground, ANCHOR_MIN_X, ANCHOR_MAX_X, ANCHOR_MIN_Z, ANCHOR_MAX_Z);
        ground.forceloadSectionCentre(BRIDGE_WEST, BRIDGE_Z);
        ground.forceloadSectionCentre(BRIDGE_MIDDLE, BRIDGE_Z);
        ground.forceloadSectionCentre(BRIDGE_EAST, BRIDGE_Z);

        int playerChunkX = centreChunk(PLAYER_SECTION_X);
        int playerChunkZ = centreChunk(PLAYER_SECTION_Z);
        ground.park(playerChunkX, playerChunkZ);
        ground.settle(regionizer);

        LongSet watched = watchedSections(playerChunkX, playerChunkZ);
        String player = new String("EpicSkydex");
        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(
                regionizer, key -> watched.contains(key) ? List.of(player) : List.of());
        index.reconcileWatcher(player, watched);

        long sectionsRemovedBefore = regionizer.sectionsRemoved();
        int liveBefore = regionizer.liveChunkCount();

        ground.releaseSectionCentre(BRIDGE_MIDDLE, BRIDGE_Z);
        ground.settle(regionizer);

        // A section is eight chunks wide and a holder reaches HOLDER_HALO_EXTRA chunks past FULL —
        // more than a section — so the neighbours' tickets cover every chunk of the released section
        // whatever is done to it.
        // This is not a property of this arrangement — no arrangement beats it, which is why three
        // of them failed on the server before the cause was understood.
        assertThat(regionizer.liveChunkCount())
                .as("not one chunk of the released section left the partition")
                .isEqualTo(liveBefore);
        assertThat(regionizer.sectionsRemoved()).isEqualTo(sectionsRemovedBefore);
        assertThat(index.splitMoves()).isZero();

        // Releasing the whole bridge does not help either, which was the second thing tried.
        ground.releaseSectionCentre(BRIDGE_WEST, BRIDGE_Z);
        ground.releaseSectionCentre(BRIDGE_EAST, BRIDGE_Z);
        ground.settle(regionizer);

        assertThat(regionizer.sectionsRemoved())
                .as("the anchor and the player still cover the whole bridge with holders")
                .isEqualTo(sectionsRemovedBefore);
        assertThat(index.splitMoves()).isZero();
    }

    @Test
    @DisplayName("a bridge force-loaded solid releases nothing, however many sections wide it is")
    void aSolidBridgeReleasesNothing() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(dimension("solid_bridge"));
        Ground ground = new Ground(Release.NOT_FULL);

        buildAnchor(ground, ANCHOR_MIN_X, ANCHOR_MAX_X, ANCHOR_MIN_Z, ANCHOR_MAX_Z);
        // The recipe taken literally: three sections wide, and each of them force-loaded as a whole
        // section the way `/forceload add <corner> <corner>` does it.
        ground.forceloadWholeSection(BRIDGE_WEST, BRIDGE_Z);
        ground.forceloadWholeSection(BRIDGE_MIDDLE, BRIDGE_Z);
        ground.forceloadWholeSection(BRIDGE_EAST, BRIDGE_Z);

        int playerChunkX = centreChunk(PLAYER_SECTION_X);
        int playerChunkZ = centreChunk(PLAYER_SECTION_Z);
        ground.park(playerChunkX, playerChunkZ);
        ground.settle(regionizer);

        LongSet watched = watchedSections(playerChunkX, playerChunkZ);
        String player = new String("EpicSkydex");
        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(
                regionizer, key -> watched.contains(key) ? List.of(player) : List.of());
        index.reconcileWatcher(player, watched);

        assertThat(regionizer.regionCount()).as("one region: the bridge is closed").isEqualTo(1);
        long sectionsRemovedBefore = regionizer.sectionsRemoved();

        ground.releaseWholeSection(BRIDGE_MIDDLE, BRIDGE_Z);
        ground.settle(regionizer);

        // The two neighbouring sections are force-loaded to their own edges, and each halo reaches
        // two chunks past it. The middle section keeps its outer two chunk columns on each side —
        // 32 of its 64 chunks — so it never reaches zero and never retires.
        assertThat(regionizer.regionAt(section(BRIDGE_MIDDLE, BRIDGE_Z)))
                .as("the middle section is still in the partition, held by its neighbours' halos")
                .isNotNull();
        assertThat(regionizer.sectionsRemoved())
                .as("nothing left the partition, so nothing could split")
                .isEqualTo(sectionsRemovedBefore);
        assertThat(regionizer.regionCount()).isEqualTo(1);
        assertThat(index.splitMoves()).isZero();
    }

    @Test
    @DisplayName("a player one chunk closer than their loading halo holds the bridge open")
    void aPlayerWithinTheirHaloOfTheBridgeHoldsItOpen() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(dimension("too_close"));
        Ground ground = new Ground(Release.NOT_FULL);

        buildAnchor(ground, ANCHOR_MIN_X, ANCHOR_MAX_X, ANCHOR_MIN_Z, ANCHOR_MAX_Z);
        ground.forceloadSectionCentre(BRIDGE_WEST, BRIDGE_Z);
        ground.forceloadSectionCentre(BRIDGE_MIDDLE, BRIDGE_Z);
        ground.forceloadSectionCentre(BRIDGE_EAST, BRIDGE_Z);

        // The middle section runs to chunk 3983 on its east side. A player halo reaches
        // PLAYER_HALO chunks, so parking on 3995 puts exactly one chunk of it under their tickets —
        // and one chunk is a whole section's worth of survival.
        int playerChunkX = ((BRIDGE_MIDDLE + 1) << RegionSections.SHIFT) - 1 + PLAYER_HALO;
        int playerChunkZ = centreChunk(PLAYER_SECTION_Z);
        assertThat(playerChunkX).as("one chunk closer than the arrangement allows").isEqualTo(3995);

        ground.park(playerChunkX, playerChunkZ);
        ground.settle(regionizer);

        LongSet watched = watchedSections(playerChunkX, playerChunkZ);
        String player = new String("EpicSkydex");
        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(
                regionizer, key -> watched.contains(key) ? List.of(player) : List.of());
        index.reconcileWatcher(player, watched);

        long sectionsRemovedBefore = regionizer.sectionsRemoved();
        ground.releaseSectionCentre(BRIDGE_MIDDLE, BRIDGE_Z);
        ground.settle(regionizer);

        assertThat(regionizer.regionAt(section(BRIDGE_MIDDLE, BRIDGE_Z)))
                .as("the player's own tickets are holding the section they were trying to release")
                .isNotNull();
        assertThat(regionizer.sectionsRemoved()).isEqualTo(sectionsRemovedBefore);
        assertThat(index.splitMoves()).isZero();
    }

    @Test
    @DisplayName("a player in the larger block splits the region and migrates nothing")
    void aPlayerInTheLargerBlockMigratesNothing() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(dimension("larger_block"));
        Ground ground = new Ground(Release.NOT_FULL);

        // Same corridor, but the anchor is 3x3 instead of 5x5, so with the bridge section it holds
        // ten sections against the player's seventeen.
        buildAnchor(ground, ANCHOR_MAX_X - 2, ANCHOR_MAX_X, ANCHOR_MIN_Z + 1, ANCHOR_MAX_Z - 1);
        ground.forceloadSectionCentre(BRIDGE_WEST, BRIDGE_Z);
        ground.forceloadSectionCentre(BRIDGE_MIDDLE, BRIDGE_Z);
        ground.forceloadSectionCentre(BRIDGE_EAST, BRIDGE_Z);

        int playerChunkX = centreChunk(PLAYER_SECTION_X);
        int playerChunkZ = centreChunk(PLAYER_SECTION_Z);
        ground.park(playerChunkX, playerChunkZ);
        ground.settle(regionizer);

        LongSet watched = watchedSections(playerChunkX, playerChunkZ);
        String player = new String("EpicSkydex");
        RegionizedTrackerIndex<String> index = new RegionizedTrackerIndex<>(
                regionizer, key -> watched.contains(key) ? List.of(player) : List.of());
        index.reconcileWatcher(player, watched);

        assertThat(regionizer.regionCount()).isEqualTo(1);
        assertThat(sectionsIn(regionizer, section(PLAYER_SECTION_X, PLAYER_SECTION_Z)))
                .as("one region, so both blocks answer with the same size: 9 anchor, 3 bridge, 16 halo")
                .isEqualTo(28);

        ground.releaseSectionCentre(BRIDGE_MIDDLE, BRIDGE_Z);
        ground.settle(regionizer);

        // The split is real — this is not a case of nothing happening.
        assertThat(regionizer.regionCount()).as("the cut still disconnects the region").isEqualTo(2);
        assertThat(sectionsIn(regionizer, section(PLAYER_SECTION_X, PLAYER_SECTION_Z))).isEqualTo(17);
        assertThat(sectionsIn(regionizer, section(ANCHOR_MAX_X, ANCHOR_MAX_Z - 1))).isEqualTo(10);

        // And it migrates nothing, because the largest component keeps the region identity and the
        // largest component is the one holding every watched section. This is the shape of all nine
        // splits observed in the field so far.
        assertThat(index.splitMoves())
                .as("the watched sections never changed owner, so no migration was needed")
                .isZero();
        for (LongIterator iterator = watched.iterator(); iterator.hasNext();) {
            long key = iterator.nextLong();
            assertThat(index.watchersOf(key)).containsExactly(player);
        }
        assertThat(regionizer.verifyInvariants()).isZero();
    }
}
