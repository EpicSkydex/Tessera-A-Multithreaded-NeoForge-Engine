/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.spawn.SpawnRouter;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Routing a spawn to the region that owns the ground it lands on.
 *
 * <h2>What failure here means</h2>
 * Not a crash. An unrouted cross-region spawn inserts an entity into a section another worker owns
 * and may be iterating — corruption that surfaces as a missing or duplicated mob minutes later and
 * nowhere near the cause. It was found on ATM10 only because the ownership assertion counted it:
 * 8 occurrences in 124 538 checks, every one from vanilla's own {@code NaturalSpawner} walking a
 * spawn pack over a region edge.
 *
 * <h2>Why the partition is built by loading chunks</h2>
 * Same reason as {@link RegionizedTrackerIndexTest}: calling the routing with a hand-made region
 * would prove the method does what it says, not that the section-to-region mapping the real caller
 * sees leads to it. Every region below is one the regionizer built from {@code addChunk}.
 */
public class SpawnRouterTest {
    private static ResourceKey<Level> dimension(String name) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.fromNamespaceAndPath("tessera", name));
    }

    /** Section keys are 8x8 chunks; chunk (n*8, m*8) is the origin of section (n, m). */
    private static long section(int sectionX, int sectionZ) {
        return RegionSections.asLong(sectionX, sectionZ);
    }

    /** Loads the 8x8 chunks of one section, which is the smallest thing a region can be built from. */
    private static void loadSection(ThreadedRegionizer regionizer, int sectionX, int sectionZ) {
        for (int chunkX = sectionX * 8; chunkX < sectionX * 8 + 8; chunkX++) {
            for (int chunkZ = sectionZ * 8; chunkZ < sectionZ * 8 + 8; chunkZ++) {
                regionizer.addChunk(chunkX, chunkZ);
            }
        }
    }

    /**
     * Two regions far enough apart that the merge radius cannot join them — the shape the ATM10
     * chunkloader sandbox had, and the only shape in which this bug exists at all.
     */
    private static ThreadedRegionizer twoIslands(String name) {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(dimension(name));
        loadSection(regionizer, 0, 0);
        loadSection(regionizer, 10, 0);
        assertThat(regionizer.regionCount())
                .as("sections 10 apart, merge radius 1 — these must not be one region")
                .isEqualTo(2);
        return regionizer;
    }

    /**
     * Runs {@code body} on a real {@link TickThread} holding {@code claim}, and rethrows whatever it
     * threw. Ownership is not something a test can fake: {@code currentContext()} reads the thread.
     */
    private static void holding(Region claim, Runnable body) throws InterruptedException {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new TickThread(() -> {
            TickThread.enterRegion(claim);
            try {
                body.run();
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                TickThread.exitRegion();
            }
        }, "tessera-spawn-test");

        thread.start();
        thread.join();

        if (failure.get() != null) {
            throw new AssertionError("body failed while holding " + claim, failure.get());
        }
    }

    // --- the defect this slice exists for ------------------------------------------------------

    @Test
    @DisplayName("a spawn landing in another region is posted there, not inserted here")
    void foreignSpawnIsPostedNotInserted() throws InterruptedException {
        ThreadedRegionizer regionizer = twoIslands("foreign");
        Region here = regionizer.regionAt(section(0, 0));
        Region owner = regionizer.regionAt(section(10, 0));

        SpawnRouter<String> router = new SpawnRouter<>(regionizer);
        List<String> inserted = new ArrayList<>();

        holding(here, () -> {
            boolean routed = router.postIfForeign(section(10, 0), "zombie", inserted::add);

            assertThat(routed)
                    .as("the caller must be told to stop; this is what the old behaviour got wrong")
                    .isTrue();
            assertThat(inserted)
                    .as("nothing may enter the world from a thread that does not own the ground")
                    .isEmpty();
        });

        assertThat(router.posted()).isEqualTo(1);
        assertThat(router.applied()).as("posted, but not yet delivered").isZero();

        // The owning region takes its claim and drains, exactly as enterLevelRegion does at the
        // start of a region tick.
        holding(owner, () -> owner.inbox().drain(owner));

        assertThat(inserted).as("delivered on the owner's thread, one tick later").containsExactly("zombie");
        assertThat(router.applied()).isEqualTo(1);
        assertThat(router.posted()).as("every posted spawn was delivered").isEqualTo(router.applied());
    }

    @Test
    @DisplayName("the delivered spawn does not route a second time")
    void deliveryDoesNotReroute() throws InterruptedException {
        ThreadedRegionizer regionizer = twoIslands("reentry");
        Region here = regionizer.regionAt(section(0, 0));
        Region owner = regionizer.regionAt(section(10, 0));

        SpawnRouter<String> router = new SpawnRouter<>(regionizer);
        AtomicBoolean routedAgain = new AtomicBoolean(true);

        holding(here, () -> router.postIfForeign(section(10, 0), "creeper", subject ->
        // Asking again from inside the delivery, about ground this thread does not own either.
        // Without the guard this posts once more and the two regions trade the mob forever.
        routedAgain.set(router.postIfForeign(section(0, 0), subject, ignored -> {}))));

        holding(owner, () -> owner.inbox().drain(owner));

        assertThat(routedAgain.get())
                .as("a delivery must insert, never re-post")
                .isFalse();
        assertThat(router.posted()).as("exactly one post, not a ping-pong").isEqualTo(1);

        // And it is not the delivery's own ground either. Without the section guard in deliverHere,
        // every spawn that happens anywhere during a delivery would be attributed to that delivery's
        // ground retiring, and the counter that explains the addEntity violations would count
        // something else entirely.
        assertThat(router.groundRetiredUnderDelivery())
                .as("a spawn elsewhere during a delivery is not that delivery's ground retiring")
                .isZero();
    }

    // --- the delivery race, measured on ATM10 --------------------------------------------------

    /**
     * Models {@code ServerLevel.addEntity}: ask the router, and insert only if it says to — with the
     * insert itself being another {@code addEntity} at the same position.
     * <p>
     * That recursion is not decoration. In production the delivery calls {@code addFreshEntity},
     * which re-enters {@code addEntity} and therefore the router, which is the only reason the
     * delivery branch is ever reached. A test whose insert callback writes straight to a list never
     * exercises it, and the first version of these two tests did exactly that and proved nothing.
     */
    private static void addEntity(SpawnRouter<String> router, long section, String subject, List<String> world) {
        if (!router.postIfForeign(section, subject, delivered -> addEntity(router, section, delivered, world))) {
            world.add(subject);
        }
    }

    private static void unloadSection(ThreadedRegionizer regionizer, int sectionX, int sectionZ) {
        for (int chunkX = sectionX * 8; chunkX < sectionX * 8 + 8; chunkX++) {
            for (int chunkZ = sectionZ * 8; chunkZ < sectionZ * 8 + 8; chunkZ++) {
                regionizer.removeChunk(chunkX, chunkZ);
            }
        }
    }

    @Test
    @DisplayName("ground that retired under a pending delivery is inserted, counted, and never lost")
    void deliveryToRetiredGroundIsAttributed() throws InterruptedException {
        ThreadedRegionizer regionizer = twoIslands("retired");
        Region here = regionizer.regionAt(section(0, 0));
        Region owner = regionizer.regionAt(section(10, 0));

        SpawnRouter<String> router = new SpawnRouter<>(regionizer);
        List<String> world = new ArrayList<>();

        holding(here, () -> addEntity(router, section(10, 0), "bat", world));
        assertThat(router.posted()).isEqualTo(1);
        assertThat(world).isEmpty();

        // The ground unloads between posting and delivery — what a moving player does continuously.
        // This is the one way a section can leave the region holding the message: a split is refused
        // while an inbox is not empty, and a merge carries the inbox across with the ground.
        unloadSection(regionizer, 10, 0);
        assertThat(regionizer.regionAt(section(10, 0)))
                .as("nobody owns it now, so there is nobody to hand it on to")
                .isNull();

        holding(owner, () -> owner.inbox().drain(owner));

        assertThat(world).as("deferred, never deleted — that is the whole point of the inbox").containsExactly("bat");
        assertThat(router.groundRetiredUnderDelivery())
                .as("the explanation for the violations at addEntity, counted where it happens")
                .isEqualTo(1);
        assertThat(router.unattributed())
                .as("and counted as what it is: ground no region owns")
                .isEqualTo(1);
        assertThat(router.posted()).as("the §2 pairing survives").isEqualTo(router.applied());
    }

    @Test
    @DisplayName("a delivery onto ground that is still its own is not counted as anything")
    void ordinaryDeliveryIsSilent() throws InterruptedException {
        ThreadedRegionizer regionizer = twoIslands("ordinary");
        Region here = regionizer.regionAt(section(0, 0));
        Region owner = regionizer.regionAt(section(10, 0));

        SpawnRouter<String> router = new SpawnRouter<>(regionizer);
        List<String> world = new ArrayList<>();

        holding(here, () -> addEntity(router, section(10, 0), "husk", world));
        holding(owner, () -> owner.inbox().drain(owner));

        // The common case by an enormous margin. If this ever counts something, the counter above
        // stops meaning "the ground retired" and starts meaning "a delivery happened".
        assertThat(world).containsExactly("husk");
        assertThat(router.groundRetiredUnderDelivery()).isZero();
        assertThat(router.unattributed()).isZero();
        assertThat(router.delivered()).as("it was a delivery, though").isEqualTo(1);
    }

    // --- the cases that must keep behaving exactly as before -----------------------------------

    @Test
    @DisplayName("a spawn inside the held region is left alone")
    void localSpawnIsNotRouted() throws InterruptedException {
        ThreadedRegionizer regionizer = twoIslands("local");
        Region here = regionizer.regionAt(section(0, 0));

        SpawnRouter<String> router = new SpawnRouter<>(regionizer);
        List<String> inserted = new ArrayList<>();

        holding(here, () -> {
            boolean routed = router.postIfForeign(section(0, 0), "pig", inserted::add);
            assertThat(routed).isFalse();
            inserted.add("pig");
        });

        assertThat(router.posted()).isZero();
        assertThat(router.local()).isEqualTo(1);
        assertThat(inserted).containsExactly("pig");
    }

    @Test
    @DisplayName("ground no region owns is inserted where it was asked for, not posted")
    void unattributedSpawnIsNotRouted() throws InterruptedException {
        ThreadedRegionizer regionizer = twoIslands("unowned");
        Region here = regionizer.regionAt(section(0, 0));

        SpawnRouter<String> router = new SpawnRouter<>(regionizer);

        holding(here, () -> {
            // Section 50 is loaded by nobody. There is no owning thread to defer to, so vanilla's
            // behaviour is the only available one — and posting to a region that does not exist
            // would be the silent-deletion failure this whole design rejects.
            boolean routed = router.postIfForeign(section(50, 0), "bat", subject -> {});
            assertThat(routed).isFalse();
        });

        assertThat(router.posted()).isZero();
        assertThat(router.unattributed()).isEqualTo(1);
    }

    @Test
    @DisplayName("a thread holding no claim is not the router's decision to make")
    void noClaimIsLeftToTheAssertion() {
        ThreadedRegionizer regionizer = twoIslands("noclaim");
        SpawnRouter<String> router = new SpawnRouter<>(regionizer);

        // Called from the JUnit thread, which is not a TickThread and holds nothing. Answering here
        // would hide a genuine violation behind a deferral; the ownership assertion downstream is
        // what reports it.
        boolean routed = router.postIfForeign(section(10, 0), "ghast", subject -> {});

        assertThat(routed).isFalse();
        assertThat(router.posted()).isZero();
        assertThat(router.unclaimed()).as("counted as what it is, not folded into the local count").isEqualTo(1);
        assertThat(router.local()).isZero();
    }
}
