package com.epicskydex.server_engine_1_21_1_neoforge.guard;

import java.util.List;

/**
 * One known chunk-system or tick optimizer, and what it does to this engine.
 *
 * @param modId       the mod id as it appears in the loading mod list; a mod whose id equals this
 *                    or begins with {@code modId + "_"} matches, because C2ME ships as a family of
 *                    modules ({@code c2me_base}, {@code c2me_rewrites_chunk_system}, …) and any one
 *                    of them is enough to be present
 * @param displayName how the mod calls itself, for the refusal message
 * @param measured    whether this mod's interference with this engine has actually been
 *                    <i>observed</i>, or whether it is on the list because of what it advertises.
 *                    The distinction is deliberate and is printed: a blacklist entry nobody has
 *                    ever seen fire is a guess, and telling an operator that a guess is a
 *                    measurement is how a guard loses its credibility the first time it is wrong.
 * @param conflict    what it replaces, in terms of this engine
 * @param remedy      the concrete line to change, where one exists, or {@code null} where the only
 *                    remedy is removing the mod
 * @param overrideRequirement what the operator must <i>also</i> do if they permit this mod through
 *                    the override, or {@code null} where permitting it is sufficient on its own.
 *                    This is not the same field as {@code remedy}: a remedy is how to avoid the
 *                    refusal, this is what is still mandatory after choosing to ignore it. The
 *                    override exists because some of these mods can be made to work, and an
 *                    operator who takes that path and is not told the rest of the conditions has
 *                    been given a switch that quietly corrupts their server
 */
public record Optimizer(
        String modId,
        String displayName,
        boolean measured,
        String conflict,
        String remedy,
        String overrideRequirement) {

    /**
     * The mods this engine refuses to boot alongside.
     * <p>
     * Two of these — Lithium and C2ME — are here because they were measured doing exactly what the
     * {@code conflict} line says, and both cost days to find precisely because neither of them
     * <i>failed</i>. The rest are here because they rewrite the same surfaces and have not been
     * measured against this engine at all. That is not a claim that they break it.
     * <p>
     * This list is the weaker half of the protection and it is expected to go stale. The half that
     * does not go stale is {@link CallSiteVerifier}, which checks the engine's own call sites are
     * still in the bytecode after every mixin in the pack has been applied, and therefore catches a
     * mod nobody has heard of.
     */
    public static final List<Optimizer> KNOWN = List.of(
            new Optimizer(
                    "lithium", "Lithium", true,
                    "@Overwrite on ServerChunkCache.getChunk replaces the whole method, deleting the "
                            + "region-ownership fast path. Measured as literally zero owned chunk reads in a boot "
                            + "where the clean room produces about 1.3 billion. It does not crash and it does not warn.",
                    "config/lithium.properties: mixin.world.chunk_access=false",
                    lithiumOverrideRequirement("lithium")),
            new Optimizer(
                    "radium", "Radium", false,
                    "A Lithium fork, so it carries the same world.chunk_access overwrite of ServerChunkCache.getChunk "
                            + "and the same entity.inactive_navigations implementation.",
                    "config/radium.properties: mixin.world.chunk_access=false",
                    lithiumOverrideRequirement("radium")),
            new Optimizer(
                    "canary", "Canary", false,
                    "A Lithium fork, so it carries the same world.chunk_access overwrite of ServerChunkCache.getChunk "
                            + "and the same entity.inactive_navigations implementation.",
                    "config/canary.properties: mixin.world.chunk_access=false",
                    lithiumOverrideRequirement("canary")),
            new Optimizer(
                    "c2me", "Concurrent Chunk Management Engine", true,
                    "Injects a cancellable shortcut at the HEAD of ServerChunkCache.getChunk, which answers first "
                            + "for every off-thread caller and cancels the method before one line of the fast path runs; "
                            + "asserts main-thread-only in ChunkMap.removeEntity, which a region worker trips; loads chunks "
                            + "on its own threads, which masked a real deadlock in the engine for weeks; and breaks "
                            + "/forceload, so no headless test can populate a second region.",
                    "the companion mod's MixinSquared shims already handle both injections — see mixin/compat. "
                            + "If they are loaded, this is the one entry where the override is a considered choice "
                            + "rather than a gamble.",
                    null),
            new Optimizer(
                    "krypton", "Krypton", false,
                    "Rewrites network and player-tracking paths. Not measured against this engine; the exposure is "
                            + "that packet handling is where the engine's thread-confinement assumption is thinnest.",
                    null, null),
            new Optimizer(
                    "vmp", "Very Many Players", false,
                    "Rewrites chunk ticket management, player tracking and server-thread scheduling — the same "
                            + "surfaces the regionizer partitions. Not measured against this engine.",
                    null, null),
            new Optimizer(
                    "modernfix", "ModernFix", false,
                    "Patches chunk serialisation, block-entity ticking and dynamic resource loading. Not measured "
                            + "against this engine; the block-entity ticking patches are the part that overlaps.",
                    "config/modernfix-mixins.properties, per-feature switches",
                    null),
            new Optimizer(
                    "aiimprovements", "AI Improvements", false,
                    "Rewrites goal selection and entity AI, which run inside a region claim on a worker thread. "
                            + "Not measured against this engine.",
                    "config/aiimprovements-common.toml, per-feature switches",
                    null),
            new Optimizer(
                    "aitweaks", "AI Tweaks", false,
                    "Rewrites goal selection and entity AI, which run inside a region claim on a worker thread. "
                            + "Not measured against this engine.",
                    null, null));

    /**
     * {@return what an operator must still do after permitting Lithium or one of its forks}
     * <p>
     * The engine now implements active-navigation tracking itself, and Lithium's
     * {@code entity.inactive_navigations} implements the same thing. Two implementations do not
     * merely duplicate work: each maintains its own idea of which navigations are active, and
     * Lithium's redirect empties the set the engine's routing was about to walk. The result is mobs
     * that stop reacting to the world they are pathing through, and — because the engine's half
     * routes cross-region recomputes through an inbox — recomputes that are filtered by one system
     * and dispatched by the other.
     * <p>
     * There is no arrangement in which both may run. This is stated as an <i>additional</i>
     * requirement rather than folded into the remedy, because an operator reaching for the override
     * has already decided to accept the chunk-access conflict, and would otherwise never see it.
     */
    private static String lithiumOverrideRequirement(String modId) {
        return "config/" + modId + ".properties MUST also contain "
                + "mixin.entity.inactive_navigations=false. The engine implements active-navigation "
                + "tracking natively and routes cross-region path recomputes through the owning region's "
                + "inbox; " + modId + "'s version redirects the same iteration and keeps its own active set. "
                + "Running both leaves mobs that no longer react to block changes around their path, and it "
                + "is not a performance problem — it is two systems disagreeing about the same state.";
    }

    /**
     * {@return whether {@code candidateModId} is this optimizer or one of its modules}
     */
    public boolean matches(String candidateModId) {
        return candidateModId.equals(modId) || candidateModId.startsWith(modId + "_");
    }
}
