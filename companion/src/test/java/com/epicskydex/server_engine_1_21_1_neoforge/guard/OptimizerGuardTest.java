package com.epicskydex.server_engine_1_21_1_neoforge.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests the refusal message and the mod-id matching, which are the two parts of the boot guard that
 * do not need a loading mod list.
 * <p>
 * The message is tested because it is the entire product of this feature. A guard that refuses
 * correctly and then prints something an operator cannot act on has failed at the only job it has.
 */
class OptimizerGuardTest {

    @Test
    @DisplayName("a C2ME module id matches the family entry")
    void matchesModulesNotJustTheFamilyName() {
        Optimizer c2me = find("c2me");

        // C2ME does not necessarily register a mod called "c2me" — it registers its modules, and
        // c2me_rewrites_chunk_system is the one carrying the injection that silently deleted a
        // billion owned chunk reads.
        assertTrue(c2me.matches("c2me"));
        assertTrue(c2me.matches("c2me_rewrites_chunk_system"));
        assertTrue(c2me.matches("c2me_fixes_general_threading_issues"));
    }

    @Test
    @DisplayName("a mod id that merely starts with the same letters does not match")
    void doesNotMatchUnrelatedIds() {
        // The separator is required. Without it "vmp" would match "vmpsomethingelse" and the guard
        // would refuse to boot over a mod nobody has ever heard of.
        assertFalse(find("vmp").matches("vmpanything"));
        assertFalse(find("lithium").matches("lithiumcraft"));
        assertFalse(find("krypton").matches("kryptonite"));
    }

    @Test
    @DisplayName("the refusal names the mod, the conflict, the remedy and both override forms")
    void reportIsActionable() {
        Optimizer lithium = find("lithium");
        String report = OptimizerGuard.buildReport(List.of(
                new OptimizerGuard.Detection(lithium, "lithium", false)));

        assertTrue(report.contains("Lithium"), "the mod has to be named");
        assertTrue(report.contains("ServerChunkCache.getChunk"), "the conflict has to say what it replaces");
        assertTrue(report.contains("mixin.world.chunk_access=false"), "the remedy has to be the actual line to change");
        assertTrue(report.contains("-D" + OptimizerGuard.OVERRIDE_PROPERTY + "=lithium"),
                "the per-mod override has to be spelled out, not described");
        assertTrue(report.contains("-D" + OptimizerGuard.OVERRIDE_PROPERTY + "=true"),
                "the blanket override has to be offered too");
    }

    @Test
    @DisplayName("a precautionary entry says so rather than claiming a measurement")
    void distinguishesMeasuredFromPrecautionary() {
        String measured = OptimizerGuard.buildReport(List.of(
                new OptimizerGuard.Detection(find("lithium"), "lithium", false)));
        String guessed = OptimizerGuard.buildReport(List.of(
                new OptimizerGuard.Detection(find("krypton"), "krypton", false)));

        assertTrue(measured.contains("MEASURED"));
        assertTrue(guessed.contains("PRECAUTIONARY"));
        // Telling an operator that a guess is a measurement is how a guard loses its credibility the
        // first time it is wrong about a mod they actually need.
        assertFalse(guessed.contains("MEASURED"));
    }

    @Test
    @DisplayName("permitting Lithium still spells out that inactive_navigations must be off")
    void lithiumOverrideCarriesItsRemainingCondition() {
        // The engine implements active-navigation tracking natively since the first assimilation.
        // Lithium's entity.inactive_navigations does the same thing and empties the iteration the
        // engine's routing walks, so the two disagree about which mobs are pathing. An operator who
        // reaches for the override has already accepted the chunk-access conflict and would
        // otherwise never learn about this one.
        for (String modId : List.of("lithium", "radium", "canary")) {
            Optimizer optimizer = find(modId);
            assertNotNull(optimizer.overrideRequirement(), modId + " must state its override condition");
            assertTrue(optimizer.overrideRequirement().contains("mixin.entity.inactive_navigations=false"),
                    modId + " must name the exact property, not describe it");
            assertTrue(optimizer.overrideRequirement().contains("config/" + modId + ".properties"),
                    modId + " must name its own config file, not another fork's");

            String report = OptimizerGuard.buildReport(List.of(
                    new OptimizerGuard.Detection(optimizer, modId, false)));
            assertTrue(report.contains("mixin.entity.inactive_navigations=false"),
                    "the refusal report for " + modId + " must carry the condition too");
        }
    }

    @Test
    @DisplayName("an optimizer with nothing further required does not invent a condition")
    void onlyTheForksCarryTheNavigationCondition() {
        // C2ME is handled by the compat shims and needs nothing extra; claiming otherwise would
        // train operators to skim past the line that does matter.
        assertEquals(null, find("c2me").overrideRequirement());
        assertEquals(null, find("krypton").overrideRequirement());
    }

    @Test
    @DisplayName("an entry with no known switch says to remove the mod instead of leaving it blank")
    void alwaysOffersSomeRemedy() {
        for (Optimizer optimizer : Optimizer.KNOWN) {
            String report = OptimizerGuard.buildReport(List.of(
                    new OptimizerGuard.Detection(optimizer, optimizer.modId(), false)));
            assertTrue(report.contains("Remedy:"), optimizer.modId() + " has no remedy line");
        }
    }

    @Test
    @DisplayName("every mod id the brief named is on the list")
    void coversTheRequestedModIds() {
        List<String> required = List.of("lithium", "c2me", "krypton", "vmp", "modernfix", "aitweaks");
        for (String modId : required) {
            assertNotNull(find(modId), modId + " is missing from the blacklist");
        }
    }

    @Test
    @DisplayName("mod ids are unique, so one mod cannot be reported twice")
    void modIdsAreUnique() {
        assertEquals(
                Optimizer.KNOWN.size(),
                Optimizer.KNOWN.stream().map(Optimizer::modId).distinct().count());
    }

    private static Optimizer find(String modId) {
        return Optimizer.KNOWN.stream()
                .filter(optimizer -> optimizer.modId().equals(modId))
                .findFirst()
                .orElse(null);
    }
}
