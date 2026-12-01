/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.tessera.Tessera;
import net.neoforged.neoforge.tessera.region.Region;
import net.neoforged.neoforge.tessera.region.RegionSections;
import net.neoforged.neoforge.tessera.region.ThreadedRegionizer;
import net.neoforged.neoforge.tessera.thread.TickThread;
import org.junit.jupiter.api.Test;

/**
 * The check that would have caught {@code PoiManager}, and the call sites that carry it.
 *
 * <h2>The defect this pins down</h2>
 * {@code PoiManager.DistanceTracker} is one priority graph per level with no synchronisation, and
 * vanilla only ever touches it from the server thread. Under regionised ticking, ordinary mob AI
 * reaches it — {@code MoveThroughVillageGoal.canUse} to {@code isCloseToVillage} to
 * {@code sectionsToVillage} — from whichever worker happens to be ticking the mob. Two regions
 * holding village-going mobs corrupt it, which surfaced on a third party's server as
 * {@code ArrayIndexOutOfBoundsException: Index -1 out of bounds for length 129} inside
 * {@code LongLinkedOpenHashSet.removeFirstLong}.
 *
 * <h2>Why the existing check could not see it</h2>
 * {@code ensureOwned(Level)} resolves through {@code Region.coversLevel}, which is documented as
 * deliberately weak: a claim on part of a level answers yes for the whole level, because a call
 * site with no position cannot be answered precisely. The worker in that crash held eight sections
 * of the overworld and would have passed. {@link #aNarrowedClaimPassesTheWeakLevelCheck()} pins
 * that down, because the reason this defect went unseen is more useful than the fix.
 *
 * <h2>What has to fail against the old behaviour</h2>
 * Both halves. The primitive did not count its checks, so a run could report zero violations
 * without ever having asked — the failure mode this project names in {@code TESSERA.md} §3. And no
 * POI path carried a check at all, which is what {@link #everyEntryIntoTheLevelWideStructuresIsChecked()}
 * reads out of the patched sources rather than trusting.
 */
public class LevelWideStateCheckTest {
    private static Region sectioned() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addChunk(0, 0);
        Region region = regionizer.regionAt(RegionSections.fromChunk(0, 0));
        assertThat(region).isNotNull();
        return region;
    }

    /** Runs {@code body} on a tick thread holding {@code region}, or throws what it threw. */
    private static void onTickThread(Region region, Runnable body) {
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread thread = new TickThread(() -> {
            TickThread.enterRegion(region);
            try {
                body.run();
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                TickThread.exitRegion();
            }
        }, "level-wide-state-test");

        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }

        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    /**
     * The counters are static and every test in this class moves them, so each case measures its
     * own delta rather than an absolute. The policy is forced to {@code LOG} and restored: under
     * {@code OFF} nothing would be counted and every assertion here would pass for the wrong
     * reason, and under {@code STRICT} the reporting case would throw instead of counting.
     */
    private record Delta(long checks, long violations) {}

    private static Delta measure(Runnable body) {
        Tessera.Policy previous = Tessera.policy();
        Tessera.setPolicy(Tessera.Policy.LOG);
        long checksBefore = Tessera.levelWideChecks();
        long violationsBefore = Tessera.levelWideViolations();
        try {
            body.run();
        } finally {
            Tessera.setPolicy(previous);
        }

        return new Delta(Tessera.levelWideChecks() - checksBefore, Tessera.levelWideViolations() - violationsBefore);
    }

    @Test
    void aWorkerTouchingItsOwnSectionIsPermittedAndCounted() {
        // The bounded exception, and what the measurement turned this check into. A worker reaching
        // level-wide POI storage is not a violation as long as the section is its own: the container
        // is concurrent and the entries never collide. 5 545 454 accesses on 451 mods, none outside.
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addChunk(64, 64);
        Region region = regionizer.regionAt(RegionSections.fromChunk(64, 64));
        long own = net.minecraft.core.SectionPos.asLong(new net.minecraft.core.BlockPos(64 * 16, 64, 64 * 16));

        Delta delta = measure(() -> onTickThread(region, () -> Tessera.requireOwnSection("POI section storage", own)));

        assertThat(delta.violations()).as("its own ground, so the concurrency argument holds").isZero();
        assertThat(delta.checks()).as("and it is still counted, or a clean run cannot be told from an unreached one").isEqualTo(1);
    }

    /**
     * "No violations" only means something if it can be told from "never reached", and once six
     * structures share one counter the total cannot tell them apart. A run where five million clean
     * accesses all came from POI storage and {@code StructureCheck} was never entered reads exactly
     * like a run where both were exercised.
     */
    @Test
    void everyStructureIsCountedUnderItsOwnName() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addChunk(64, 64);
        Region region = regionizer.regionAt(RegionSections.fromChunk(64, 64));
        long own = net.minecraft.core.SectionPos.asLong(new net.minecraft.core.BlockPos(64 * 16, 64, 64 * 16));

        long poiBefore = Tessera.levelWideByStructure().getOrDefault("test POI storage", 0L);
        long structureBefore = Tessera.levelWideByStructure().getOrDefault("test structure cache", 0L);

        measure(() -> onTickThread(region, () -> {
            Tessera.requireOwnSection("test POI storage", own);
            Tessera.requireOwnSection("test POI storage", own);
            Tessera.requireOwnChunk("test structure cache", net.minecraft.world.level.ChunkPos.asLong(64, 64));
        }));

        assertThat(Tessera.levelWideByStructure().get("test POI storage") - poiBefore).isEqualTo(2);
        assertThat(Tessera.levelWideByStructure().get("test structure cache") - structureBefore).isEqualTo(1);
        assertThat(Tessera.levelWideByStructure())
                .as("a structure nothing reached must be absent rather than reported as clean")
                .doesNotContainKey("test structure that was never touched");
    }

    @Test
    void aWorkerTouchingSomebodyElsesSectionIsAViolation() {
        // The case the whole repair rests on not happening. A concurrent map makes simultaneous
        // access safe; it does not make two workers writing the same POI section safe. If this ever
        // fires, the disjointness premise is gone and a container swap is no longer the fix.
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addChunk(64, 64);
        Region region = regionizer.regionAt(RegionSections.fromChunk(64, 64));
        long foreign = net.minecraft.core.SectionPos.asLong(new net.minecraft.core.BlockPos(4096, 64, 4096));

        Delta delta = measure(() -> onTickThread(region, () -> Tessera.requireOwnSection("POI section storage", foreign)));

        assertThat(delta.violations()).isEqualTo(1);
        assertThat(delta.checks()).isEqualTo(1);
    }

    @Test
    void aLevelWideClaimMay() {
        Delta delta = measure(() -> onTickThread(Region.forLevel(Level.OVERWORLD),
                () -> Tessera.requireOwnSection("POI distance graph", 0L)));

        assertThat(delta.violations()).isZero();
        assertThat(delta.checks()).as("a passing check still counts, or clean and unreached read alike").isEqualTo(1);
    }

    @Test
    void aThreadHoldingNoClaimAtAllIsVanillaAndIsNotReported() {
        // The chunk loader and the client reach POI storage with no region context. They are alone
        // by construction, and reporting them would bury every real finding under noise.
        Delta delta = measure(() -> Tessera.requireOwnSection("POI section storage", 0L));

        assertThat(delta.violations()).isZero();
        assertThat(delta.checks()).isEqualTo(1);
    }

    @Test
    void thePhaseFormCountsTheSameWay() {
        // The overload that predates this change guarded level-wide *phases* and never counted, so a
        // clean run said nothing about whether it had run.
        Delta delta = measure(() -> onTickThread(sectioned(), () -> Tessera.requireLevelWideClaim("POI storage tick")));

        assertThat(delta.violations()).isEqualTo(1);
        assertThat(delta.checks()).isEqualTo(1);
    }

    /**
     * The weak check is weak on purpose, and this is what that costs.
     * <p>
     * Asserted against the predicate {@code ensureOwned(Level)} resolves through, rather than
     * against the method, because building a {@code Level} in a unit test would test the harness.
     * The point stands either way: whoever reaches for {@code ensureOwned(Level)} here gets a pass
     * from a worker holding eight sections, which is exactly the thread in the crash.
     */
    @Test
    void aNarrowedClaimPassesTheWeakLevelCheck() {
        Region region = sectioned();

        assertThat(region.isLevelWide()).as("a sectioned claim, like the one in the crash").isFalse();
        assertThat(region.coversLevel(Level.OVERWORLD))
                .as("ensureOwned(Level) would pass here — it is not the instrument for this question")
                .isTrue();
        assertThat(region.covers(Level.OVERWORLD, RegionSections.fromChunk(1000, 1000)))
                .as("the positioned check does answer, which is why it is the one that works today")
                .isFalse();
    }

    // -- the classification that decides the repair ---------------------------------------------

    /**
     * The number that answers §9 rule 1 for this state, and the packing trap it has to survive.
     * <p>
     * A vanilla {@code SectionPos} is sixteen blocks on a side; a partition section is eight chunks,
     * 128 blocks. Reading one as the other produces a number that is plausible and wrong everywhere
     * except at the origin, so the origin is the one place this test must <i>not</i> rely on.
     */
    @Test
    void aViolatingAccessIsClassifiedAgainstTheClaimItWasMadeUnder() {
        ThreadedRegionizer regionizer = new ThreadedRegionizer(Level.OVERWORLD);
        regionizer.addChunk(64, 64);
        Region region = regionizer.regionAt(RegionSections.fromChunk(64, 64));
        assertThat(region).isNotNull();

        // A vanilla section inside chunk (64, 64) — the ground this claim holds.
        long inside = net.minecraft.core.SectionPos.asLong(new net.minecraft.core.BlockPos(64 * 16, 64, 64 * 16));
        // And one far enough away that no merge radius reaches it.
        long outside = net.minecraft.core.SectionPos.asLong(new net.minecraft.core.BlockPos(4096, 64, 4096));

        long inClaimBefore = Tessera.levelWideAccessesInClaim();
        long outsideBefore = Tessera.levelWideAccessesOutsideClaim();

        measure(() -> onTickThread(region, () -> {
            Tessera.requireOwnSection("POI distance graph", inside);
            Tessera.requireOwnSection("POI distance graph", outside);
        }));

        assertThat(Tessera.levelWideAccessesInClaim() - inClaimBefore)
                .as("the access naming ground this worker owns — if every violation looks like this, the "
                        + "container partitions and nothing has to be posted")
                .isEqualTo(1);
        assertThat(Tessera.levelWideAccessesOutsideClaim() - outsideBefore)
                .as("and the one that does not")
                .isEqualTo(1);
    }

    @Test
    void aPassingAccessIsNotClassified() {
        // Only violations are classified. A level-wide claim owns everything, so counting it here
        // would make the pair read as "mostly fine" on a server that never violated at all.
        long before = Tessera.levelWideAccessesInClaim() + Tessera.levelWideAccessesOutsideClaim();

        measure(() -> onTickThread(Region.forLevel(Level.OVERWORLD),
                () -> Tessera.requireOwnSection("POI distance graph", 0L)));

        assertThat(Tessera.levelWideAccessesInClaim() + Tessera.levelWideAccessesOutsideClaim() - before).isZero();
    }

    // -- the call sites themselves -------------------------------------------------------------

    /**
     * Every entry into the two level-wide structures inside {@code PoiManager}, and the source file
     * that must carry the check. Read out of the patched sources, because "we added a check" is a
     * claim and this is the thing that makes it a fact.
     * <p>
     * The tracker has four doors, not one. The crash came through {@code sectionsToVillage}, but
     * {@code setDirty} is reached by every POI block placed or broken, {@code onSectionLoad} by
     * chunk loading, and {@code tick} is the legitimate level-wide path — which is checked too,
     * because a detector that only sits on paths already suspected of being wrong cannot tell
     * "never violated" from "never reached".
     */
    private static final Map<String, List<String>> REQUIRED_CALL_SITES = Map.of(
            "projects/neoforge/src/main/java/net/minecraft/world/entity/ai/village/poi/PoiManager.java",
            List.of("sectionsToVillage", "tick", "setDirty", "onSectionLoad"),
            "projects/neoforge/src/main/java/net/minecraft/world/level/chunk/storage/SectionStorage.java",
            List.of("getOrLoad"));

    private static Path repositoryRoot() {
        Path candidate = Path.of("").toAbsolutePath();
        while (candidate != null) {
            if (Files.isDirectory(candidate.resolve("patches")) && Files.isDirectory(candidate.resolve("projects"))) {
                return candidate;
            }

            candidate = candidate.getParent();
        }

        throw new IllegalStateException("Could not find the fork root from " + Path.of("").toAbsolutePath());
    }

    @Test
    void everyEntryIntoTheLevelWideStructuresIsChecked() throws IOException {
        Path root = repositoryRoot();
        List<String> missing = new ArrayList<>();

        for (Map.Entry<String, List<String>> entry : REQUIRED_CALL_SITES.entrySet()) {
            Path source = root.resolve(entry.getKey());
            assertThat(Files.isRegularFile(source)).as("patched source at %s", source).isTrue();

            List<String> lines = Files.readAllLines(source);
            for (String method : entry.getValue()) {
                if (!checkFollowsDeclarationOf(lines, method)) {
                    missing.add(entry.getKey() + "#" + method);
                }
            }
        }

        assertThat(missing)
                .as("entries into level-wide POI state with no check on them — each one is a door the "
                        + "PoiManager race can come back through, unreported")
                .isEmpty();
    }

    /**
     * {@return whether {@code requireLevelWideClaim} is the first statement of {@code method}}
     * <p>
     * First statement, not merely somewhere in the file: a check placed after the mutation reports
     * corruption that has already happened. The scan is deliberately shallow — it reads the next few
     * lines after the declaration, skipping comments — because the alternative is a parser, and a
     * test nobody can read is a test nobody maintains.
     */
    private static boolean checkFollowsDeclarationOf(List<String> lines, String method) {
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (!line.contains(" " + method + "(") || !line.trim().endsWith("{")) {
                continue;
            }

            // Comments do not count against the window, and the first version of this scan let them.
            // Eight lines was generous for code and nothing at all for a call site that carries the
            // reason it exists above it: adding the explanation of why the tracker takes a lock
            // pushed the call out of range and this test reported the check missing. A checker that
            // fails on documentation teaches people to delete documentation.
            for (int j = i + 1; j < Math.min(i + 40, lines.size()); j++) {
                String body = lines.get(j).trim();
                if (body.isEmpty() || body.startsWith("//") || body.startsWith("*") || body.startsWith("/*")) {
                    continue;
                }

                return body.contains("Tessera.requireOwnSection(") || body.contains("Tessera.requireLevelWideClaim(");
            }
        }

        return false;
    }

    /**
     * The scanner has to be able to see an unchecked method, or its silence means nothing.
     */
    @Test
    void theScannerRecognisesAnUncheckedEntry() {
        List<String> checked = List.of(
                "    public int sectionsToVillage(SectionPos p_27099_) {",
                "        // a comment, which is skipped",
                "        net.neoforged.neoforge.tessera.Tessera.requireOwnSection(\"POI distance graph\", p_27099_);",
                "        this.distanceTracker.runAllUpdates();",
                "    }");

        List<String> unchecked = List.of(
                "    public int sectionsToVillage(SectionPos p_27099_) {",
                "        this.distanceTracker.runAllUpdates();",
                "        net.neoforged.neoforge.tessera.Tessera.requireOwnSection(\"POI distance graph\", p_27099_);",
                "    }");

        assertThat(checkFollowsDeclarationOf(checked, "sectionsToVillage")).isTrue();
        assertThat(checkFollowsDeclarationOf(unchecked, "sectionsToVillage"))
                .as("a check after the mutation reports corruption that has already happened")
                .isFalse();
        assertThat(checkFollowsDeclarationOf(List.of("    public void somethingElse() {", "        return;"), "sectionsToVillage"))
                .isFalse();
    }
}
