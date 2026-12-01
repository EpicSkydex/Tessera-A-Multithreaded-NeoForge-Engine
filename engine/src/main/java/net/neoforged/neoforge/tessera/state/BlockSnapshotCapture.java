/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.state;

import java.util.ArrayList;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.tessera.region.RegionizedData;

/**
 * One thread's block-snapshot capture, replacing the level-wide one.
 *
 * <h2>What was shared</h2>
 * NeoForge captures block writes so a placement can be shown to an event and undone if the event
 * cancels it. The mechanism is three fields on {@code Level}: a flag saying "capture instead of
 * notifying", a list collecting what was captured, and a second flag saying "we are restoring, do
 * not drop items". A placement sets the flag, performs its writes, reads the list, restores or
 * commits, clears the list.
 * <p>
 * Every part of that is a burst bracketed by one begin and one end, which makes it
 * <b>tick-local</b> — empty between uses, so a per-thread instance suffices and merge and split
 * cannot disturb what is not there when they happen. It is not region-lifetime state and does not
 * want {@code RegionizedState}'s migration machinery.
 *
 * <h2>Why the shared version corrupts rather than merely races</h2>
 * Two players placing blocks in two regions at the same moment is not an exotic case, and the
 * damage is not a torn list. While region A holds the capture flag, <i>every</i> write in the level
 * is diverted: region B's unrelated {@code setBlock} is recorded into A's list and, because a
 * captured write deliberately skips {@code markAndNotifyBlock}, B's block change is never sent to
 * clients and never triggers a physics update. If A's event then cancels, B's block is rolled back
 * as though it had been part of the placement. Ghost blocks, lost redstone updates, and blocks that
 * silently revert — all from a boolean nobody thought of as world state.
 *
 * <h2>The two public flags stay</h2>
 * {@code Level.captureBlockSnapshots} and {@code Level.restoringBlockSnapshots} are public fields
 * that mods read and write directly, so removing them would be a {@code NoSuchFieldError} for every
 * one of them. They remain, and the engine reads them <i>in addition to</i> this per-thread state:
 * a mod that sets the field still gets exactly the behaviour it gets today, level-wide and
 * unchanged, while NeoForge's own capture paths move here and stop colliding with each other. The
 * shim is strictly an improvement over the status quo rather than a new contract.
 */
public final class BlockSnapshotCapture {
    /**
     * Per thread, per level. One static instance rather than a field on {@code Level} because,
     * unlike the neighbour updater, this needs nothing from the level that created it — and every
     * line kept out of a patched Minecraft class is a line that costs nothing on the next rebase.
     */
    private static final RegionizedData<BlockSnapshotCapture> PER_LEVEL = new RegionizedData<>(level -> new BlockSnapshotCapture());

    private final ArrayList<BlockSnapshot> snapshots = new ArrayList<>();

    private boolean capturing;

    private boolean restoring;

    private BlockSnapshotCapture() {}

    /**
     * {@return the calling thread's capture state for {@code level}}
     */
    public static BlockSnapshotCapture of(Level level) {
        return PER_LEVEL.get(level);
    }

    /**
     * {@return the list this thread captures into}
     * <p>
     * Owned by one thread for its whole life, so it is a plain {@code ArrayList} and needs to be
     * nothing more.
     */
    public ArrayList<BlockSnapshot> snapshots() {
        return this.snapshots;
    }

    public boolean isCapturing() {
        return this.capturing;
    }

    public void setCapturing(boolean capturing) {
        this.capturing = capturing;
    }

    public boolean isRestoring() {
        return this.restoring;
    }

    public void setRestoring(boolean restoring) {
        this.restoring = restoring;
    }
}
