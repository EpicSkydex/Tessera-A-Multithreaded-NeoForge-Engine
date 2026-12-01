/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera.transfer;

import com.mojang.logging.LogUtils;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.DimensionTransition;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.Region;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Moves an entity from the region that owns it into a region that does not.
 * <p>
 * Vanilla performs a dimension change as one synchronous call: {@code Entity.changeDimension}
 * removes the entity from the source level and inserts it into the destination level in the same
 * stack frame. That is precisely the operation a regionised engine cannot express — it mutates two
 * regions at once, from one thread. Measurement confirmed it as the canonical case, tripping both
 * {@code Level.setBlock} (the arrival portal is built in the destination) and
 * {@code ServerLevel.addEntity} (the entity is inserted there).
 * <p>
 * The transfer is therefore split along the ownership boundary:
 * <ol>
 * <li><b>Source region, now.</b> A destination-typed copy is constructed and given the original's
 * state, then the original is removed. Both touch only the source and the new object, so both are
 * legal here. Nothing about the destination is read or written.
 * <li><b>Destination region, on its own tick.</b> The arrival portal is located or created and the
 * copy is inserted. Both are destination work performed by the destination's owner.
 * </ol>
 * The entity is removed before it is placed, never the reverse: a window in which it exists in
 * both levels would be an item and mob duplication bug, which is exactly the failure mode a
 * deferred-removal design produced previously.
 * <p>
 * The visible consequence is that a dimension change is no longer instantaneous — the entity is
 * gone for at least the remainder of this tick and reappears when the destination next ticks. That
 * is inherent to message passing and is the same property Folia has; it is the price of never
 * making a synchronous call into a region you do not own.
 * <p>
 * <b>Known limitation.</b> Locating the arrival portal still reads the <i>source</i> level, because
 * {@code Portal.getPortalDestination} derives the exit orientation from the entry portal's block
 * state. That read happens in step 2, from the destination's thread, and is a genuine cross-region
 * access — it is simply not one of the instrumented paths, so it does not surface in the violation
 * inventory. Closing it means capturing the entry portal's state as a plain value in step 1 and
 * threading it through {@code NetherPortalBlock}; that is a separate change and is not done here.
 */
public final class EntityTransfer {
    private static final Logger LOGGER = LogUtils.getLogger();

    private EntityTransfer() {}

    /**
     * Attempts to hand {@code entity} to the region owning {@code targetDimension}.
     *
     * @return {@code true} if the transfer was accepted and the caller must not touch the entity
     *         further this tick; {@code false} if this case is not supported, in which case the
     *         caller should fall back to the synchronous vanilla path
     */
    public static boolean beginPortalTransfer(
            ServerLevel source, Entity entity, PortalProcessor processor, ResourceKey<Level> targetDimension) {
        ServerLevel destination = source.getServer().getLevel(targetDimension);
        if (destination == null || destination.dimension() == source.dimension()) {
            return false;
        }

        // Passengers and vehicles move as a unit, and vanilla recurses through them inside
        // changeDimension. Splitting that correctly across regions needs the whole stack to
        // transfer atomically, which this protocol does not yet express. Handing it back to the
        // synchronous path keeps behaviour correct and leaves the case visible in the inventory.
        if (entity.isVehicle() || entity.isPassenger()) {
            return false;
        }

        // The gates vanilla applies before a dimension change, preserved verbatim so that routing
        // through a region does not quietly permit a transfer vanilla would have refused.
        if (!source.getServer().isLevelEnabled(destination) || !entity.canChangeDimensions(source, destination)) {
            return false;
        }

        if (!net.neoforged.neoforge.common.CommonHooks.onTravelToDimension(entity, targetDimension)) {
            return false;
        }

        // This is also what keeps players out of the protocol, and that is load-bearing rather than
        // incidental: EntityType.PLAYER is built with createNothing, whose factory returns null, so
        // a player never reaches the code below. It must not — the protocol replaces the original
        // with a fresh instance of its type, and a fresh ServerPlayer has no connection attached.
        // Players therefore keep vanilla's synchronous dimension change. Anything that ever makes
        // EntityType.PLAYER instantiable has to add an explicit refusal here first.
        Entity copy = entity.getType().create(destination);
        if (copy == null) {
            return false;
        }

        copy.restoreFrom(entity);

        // Everything the destination will need to know about the entry portal, read here where this
        // thread owns the source level. Without it, resolving the destination reaches back across the
        // region boundary for the portal's orientation and extent.
        net.minecraft.world.level.block.Portal.EntryContext captured = processor.captureEntry(source, entity);

        // Source-side removal, performed by the source's owner. Ordering is deliberate: the
        // original ceases to exist before the copy is placed, so the entity is never in two levels.
        entity.removeAfterChangingDimensions();
        source.resetEmptyTime();

        INITIATED.increment();
        if (net.neoforged.neoforge.tessera.thread.TickThread.isWorker()) {
            INITIATED_ON_WORKER.increment();
        }

        Region destinationRegion = Tessera.regionFor(targetDimension);
        destinationRegion.inbox().post(() -> materialise(source, entity, copy, destination, processor, captured));
        return true;
    }

    /**
     * Runs on the destination region's thread: finds or creates the arrival portal and inserts the
     * copy. Every world mutation here targets the destination, which the running thread owns.
     */
    /**
     * The entry portal captured on the source side, readable by the destination resolution without
     * changing any method signature.
     * <p>
     * Passing it as a parameter looked cleaner and broke the server: adding an overload moves the
     * body, and NetherPortalFix injects into that body. A signature that mods have attached to is
     * as much a part of the compatibility surface as the calls inside it, so the value travels
     * beside the call instead of through it. Set and cleared around one synchronous resolution on
     * one thread, so it is never observed by anyone else.
     */
    private static final ThreadLocal<net.minecraft.world.level.block.Portal.EntryContext> ENTRY_CAPTURE = new ThreadLocal<>();

    /**
     * {@return the entry portal captured for the transfer currently being resolved, if any}
     */
    @Nullable
    public static net.minecraft.world.level.block.Portal.EntryContext currentEntryCapture() {
        return ENTRY_CAPTURE.get();
    }

    private static void materialise(
            ServerLevel source, Entity original, Entity copy, ServerLevel destination, PortalProcessor processor,
            @Nullable net.minecraft.world.level.block.Portal.EntryContext captured) {
        DimensionTransition transition;
        ENTRY_CAPTURE.set(captured);
        try {
            transition = processor.getPortalDestination(source, original);
        } finally {
            ENTRY_CAPTURE.remove();
        }

        if (transition == null) {
            LOGGER.warn("[Tessera] Portal transfer of {} to {} found no destination; entity dropped",
                    original.getType().toShortString(), destination.dimension().location());
            return;
        }

        copy.moveTo(transition.pos().x, transition.pos().y, transition.pos().z, transition.yRot(), copy.getXRot());
        copy.setDeltaMovement(transition.speed());
        destination.addDuringTeleport(copy);
        destination.resetEmptyTime();
        transition.postDimensionTransition().onTransition(copy);
        COMPLETED.increment();
    }

    /**
     * Counts transfers that reached the destination. Paired with the inbox message count this
     * distinguishes "the message was delivered" from "the entity actually arrived" — a transfer
     * that posts but never materialises would lose the entity, and the two counters disagreeing is
     * how that becomes visible instead of silent.
     */
    private static final java.util.concurrent.atomic.LongAdder COMPLETED = new java.util.concurrent.atomic.LongAdder();

    /**
     * Transfers accepted by this protocol, and how many were begun on a pooled region worker.
     * <p>
     * Counted apart from {@link #COMPLETED} because they answer different questions and a run can
     * make one of them look like the other. "A dimension change happened" is satisfied by the server
     * thread doing it sequentially, which proves nothing about the hand-off this protocol exists for;
     * what has to be shown is a transfer <i>begun by a thread that does not own the destination</i>
     * and finished by one that does. Initiated-but-not-completed is the failure that loses entities,
     * so the pair must agree.
     */
    private static final java.util.concurrent.atomic.LongAdder INITIATED = new java.util.concurrent.atomic.LongAdder();

    private static final java.util.concurrent.atomic.LongAdder INITIATED_ON_WORKER = new java.util.concurrent.atomic.LongAdder();

    public static long completedTransfers() {
        return COMPLETED.sum();
    }

    public static long initiatedTransfers() {
        return INITIATED.sum();
    }

    public static long transfersBegunOnWorker() {
        return INITIATED_ON_WORKER.sum();
    }
}
