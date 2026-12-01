/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.tracking;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import org.slf4j.Logger;

/**
 * Runs {@link RegionizedTrackerIndex} alongside vanilla's chunk tracking and stops the server the
 * moment the two disagree.
 *
 * <h2>Why shadow mode rather than a cut-over</h2>
 * A wrong answer here is a player who silently stops being told about entities in part of the world.
 * It does not crash, it does not log, and it surfaces minutes later and nowhere near the cause. The
 * only way to find that before players do is to keep vanilla authoritative, maintain the index
 * beside it, and compare — so a defect becomes a crash at the tick that caused it rather than a bug
 * report a week later.
 * <p>
 * Off unless {@code -Dneoforge.tessera.trackerShadow=true}. It costs a comparison per tick and
 * exists to be run deliberately, not in production.
 *
 * <h2>What is compared, exactly</h2>
 * The index is keyed by <b>section</b> (8×8 chunks) and vanilla tracks by <b>chunk</b>, so the two
 * are not the same shape and "identical" would be the wrong word for the goal. The invariant that is
 * both exact and meaningful is:
 *
 * <pre>
 *   player P is in index[S]   &lt;=&gt;   P's chunk-tracking view contains at least one chunk of S
 * </pre>
 *
 * Both directions are checked and both are fatal. A missing entry is a player who stops seeing
 * things; a surplus entry is a player who would be sent updates for ground they cannot see, which is
 * wasted bandwidth now and a wrong answer as soon as anything reads the index for a decision.
 * <p>
 * The oracle is the tracking <i>view</i>, not {@code ChunkMap.isChunkTracked}. The latter also
 * excludes chunks still queued for sending, which is a transient property of the network layer and
 * has nothing to do with who is watching what.
 *
 * <h2>Restricted to loaded ground</h2>
 * A player's view reaches past the edge of the partition — they can be told about chunks the region
 * system has never seen. The index refuses to invent partition entries (that would mean merging
 * regions from whichever thread is moving a player), so sections outside the partition are excluded
 * from the comparison rather than counted as a mismatch. This is a real limit of the index and is
 * counted as {@link #outsidePartition()} so it stays visible instead of being quietly assumed
 * irrelevant.
 */
public final class TrackerShadow {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final String PROPERTY = "neoforge.tessera.trackerShadow";

    private static final boolean ENABLED = Boolean.getBoolean(PROPERTY);

    private static final Map<ResourceKey<Level>, TrackerShadow> BY_LEVEL = new ConcurrentHashMap<>();

    private final ServerLevel level;

    private final RegionizedTrackerIndex<ServerPlayer> index;

    private final LongAdder comparisons = new LongAdder();
    private final LongAdder outsidePartition = new LongAdder();

    private TrackerShadow(ServerLevel level) {
        this.level = level;
        this.index = new RegionizedTrackerIndex<>(
                Tessera.regionizerFor(level.dimension()), this::watchersCovering);
    }

    /**
     * {@return the players whose tracking view already covers {@code section}}
     * <p>
     * Handed to the index so that ground entering the partition arrives with the watchers it already
     * had. Without it a player who joins while their surroundings are still loading loses those
     * sections permanently: {@code addWatcher} skips ground the partition has not seen.
     * <p>
     * <b>Reads only.</b> An earlier version also recorded what it answered into a map the feeder
     * kept, which was wrong twice over: it was a second source of truth, and {@code addSection}
     * turns out to be reachable from a region tick — the partition reports {@code adopted from
     * tick} — so the write landed in a plain {@code HashMap} from a worker thread. The index keeps
     * the only record now, and this method touches nothing.
     */
    private List<ServerPlayer> watchersCovering(long section) {
        List<ServerPlayer> covering = new ArrayList<>();
        for (ServerPlayer player : this.level.players()) {
            // sectionsOf, not a second predicate of its own. An earlier version asked the view
            // directly, which was cheaper and answered differently in at least one case: sectionsOf
            // returns nothing for a view that is not Positioned, while view.contains does not care
            // what type it is. Two predicates for one question is a divergence generator, and the
            // shadow found it twice at the same section before this line existed.
            if (sectionsOf(player.getChunkTrackingView()).contains(section)) {
                covering.add(player);
            }
        }
        return covering;
    }

    /** {@return whether shadow mode is switched on} */
    public static boolean enabled() {
        return ENABLED;
    }

    public static TrackerShadow of(ServerLevel level) {
        return BY_LEVEL.computeIfAbsent(level.dimension(), key -> new TrackerShadow(level));
    }

    /** {@return the index being shadowed, for tests and telemetry} */
    public RegionizedTrackerIndex<ServerPlayer> index() {
        return this.index;
    }

    // --- feeding -------------------------------------------------------------------------------

    /**
     * Records that {@code player}'s tracking view has become {@code view}.
     * <p>
     * Called from the one place vanilla changes it — {@code ChunkMap.applyChunkTrackingView} — which
     * covers joining, moving, leaving and a view-distance change, so there is no second path to
     * forget about.
     */
    public static void onTrackingViewApplied(ServerLevel level, ServerPlayer player, ChunkTrackingView view) {
        if (!ENABLED) {
            return;
        }

        // Says what the view wants and nothing else. What the index currently holds is the index's
        // own business, and asking it rather than remembering it is what removed the last piece of
        // duplicated bookkeeping here — along with both defects that bookkeeping produced.
        of(level).index.reconcileWatcher(player, sectionsOf(view));
    }

    /**
     * {@return the sections a tracking view covers}
     * <p>
     * Derived from the view's own {@code contains}, not from its centre and radius. The shape is a
     * square today, but reading it through the same predicate the oracle uses means the two cannot
     * drift apart if it ever stops being one.
     * <p>
     * Public so that a test working out which sections a parked player will watch goes through this
     * method rather than re-deriving the answer. A third copy of the predicate would be the same
     * mistake as the second one, which diverged from the oracle at a section and took two runs to
     * find.
     */
    public static LongSet sectionsOf(ChunkTrackingView view) {
        LongSet sections = new LongOpenHashSet();
        if (!(view instanceof ChunkTrackingView.Positioned positioned)) {
            return sections;
        }

        int radius = positioned.viewDistance();
        int centreX = positioned.center().x;
        int centreZ = positioned.center().z;
        for (int chunkX = centreX - radius; chunkX <= centreX + radius; chunkX++) {
            for (int chunkZ = centreZ - radius; chunkZ <= centreZ + radius; chunkZ++) {
                if (view.contains(chunkX, chunkZ)) {
                    sections.add(RegionSections.fromChunk(chunkX, chunkZ));
                }
            }
        }
        return sections;
    }

    // --- verification --------------------------------------------------------------------------

    /**
     * Compares the index against vanilla and fails the tick if they disagree.
     *
     * @throws IllegalStateException naming every divergent section, which stops the server
     */
    public static void verify(ServerLevel level, List<ServerPlayer> players) {
        if (!ENABLED) {
            return;
        }
        of(level).compare(level, players);
    }

    private void compare(ServerLevel level, List<ServerPlayer> players) {
        // What vanilla says, rebuilt from scratch every time. Deriving the expectation from the same
        // bookkeeping that feeds the index would make the comparison agree with itself.
        Map<Long, Set<ServerPlayer>> expected = new Long2ObjectOpenHashMap<>();
        for (ServerPlayer player : players) {
            for (LongIterator iterator = sectionsOf(player.getChunkTrackingView()).iterator(); iterator.hasNext();) {
                expected.computeIfAbsent(iterator.nextLong(), key -> new HashSet<>()).add(player);
            }
        }

        LongSet sections = new LongOpenHashSet(expected.keySet());
        for (Region region : Tessera.regionizerFor(level.dimension()).regions()) {
            sections.addAll(this.index.payload(region).sections());
        }

        List<String> divergences = new ArrayList<>();
        for (LongIterator iterator = sections.iterator(); iterator.hasNext();) {
            long section = iterator.nextLong();

            if (Tessera.regionizerFor(level.dimension()).regionAt(section) == null) {
                // Outside the partition: the index is not allowed to hold this and vanilla may well
                // be tracking it. Counted rather than compared — see the class doc.
                this.outsidePartition.increment();
                continue;
            }

            this.comparisons.increment();
            Set<ServerPlayer> mine = this.index.watchersOf(section);
            Set<ServerPlayer> theirs = expected.getOrDefault(section, Set.of());
            if (mine.equals(theirs)) {
                continue;
            }

            Set<ServerPlayer> missing = new HashSet<>(theirs);
            missing.removeAll(mine);
            Set<ServerPlayer> surplus = new HashSet<>(mine);
            surplus.removeAll(theirs);

            divergences.add(String.format(
                    "  section [%d, %d] (chunks %d..%d, %d..%d): missing %s, surplus %s",
                    RegionSections.sectionX(section), RegionSections.sectionZ(section),
                    RegionSections.sectionX(section) << RegionSections.SHIFT,
                    (RegionSections.sectionX(section) << RegionSections.SHIFT) + (1 << RegionSections.SHIFT) - 1,
                    RegionSections.sectionZ(section) << RegionSections.SHIFT,
                    (RegionSections.sectionZ(section) << RegionSections.SHIFT) + (1 << RegionSections.SHIFT) - 1,
                    names(missing), names(surplus)));
        }

        if (divergences.isEmpty()) {
            return;
        }

        StringBuilder report = new StringBuilder();
        report.append("Tracker shadow diverged from vanilla in ").append(level.dimension().location()).append('\n');
        report.append("Vanilla is authoritative; the index is wrong. Each line is a section where the two\n");
        report.append("disagree — 'missing' is a player who would stop being told about entities there,\n");
        report.append("'surplus' is one who would be sent updates for ground they cannot see.\n");
        divergences.forEach(line -> report.append(line).append('\n'));
        report.append("Partition: ").append(Tessera.regionizerFor(level.dimension()).summary()).append('\n');
        report.append("Index migrations so far: ").append(this.index.merged()).append(" merged, ")
                .append(this.index.splitMoves()).append(" split move(s), ")
                .append(this.index.retired()).append(" retired, ")
                .append(this.index.orphaned()).append(" orphaned");

        LOGGER.error("\n{}", report);
        // Hard stop, deliberately. A tracking index that is quietly wrong is worse than a server that
        // will not run: the whole reason for shadow mode is that this defect is invisible in play.
        throw new IllegalStateException(report.toString());
    }

    private static String names(Set<ServerPlayer> players) {
        if (players.isEmpty()) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (ServerPlayer player : players) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(player.getGameProfile().getName());
        }
        return sb.toString();
    }

    // --- telemetry -----------------------------------------------------------------------------

    /** Logs what shadow mode saw, for the shutdown summary. */
    public static void logSummary() {
        if (!ENABLED) {
            return;
        }
        for (Map.Entry<ResourceKey<Level>, TrackerShadow> entry : BY_LEVEL.entrySet()) {
            TrackerShadow shadow = entry.getValue();
            RegionizedTrackerIndex<ServerPlayer> index = shadow.index;
            LOGGER.info(
                    "[Tessera] Tracker shadow {}: {} section comparison(s) agreed, {} skipped outside the partition; "
                            + "index: {} transition(s), {} merged, {} split move(s), {} retired, {} orphaned, "
                            + "{} seeded on adoption",
                    entry.getKey().location(), shadow.comparisons.sum(), shadow.outsidePartition.sum(),
                    index.transitions(), index.merged(), index.splitMoves(), index.retired(), index.orphaned(),
                    index.seeded());
            if (index.merged() == 0 || index.splitMoves() == 0) {
                LOGGER.warn("[Tessera] Tracker shadow {}: a migration path never ran ({} merged, {} split). "
                        + "Agreement proves nothing about the path that did not execute.",
                        entry.getKey().location(), index.merged(), index.splitMoves());
            }
        }
    }

    /** {@return section comparisons that agreed} */
    public long comparisons() {
        return this.comparisons.sum();
    }

    /** {@return sections skipped because the partition does not cover them} */
    public long outsidePartition() {
        return this.outsidePartition.sum();
    }
}
