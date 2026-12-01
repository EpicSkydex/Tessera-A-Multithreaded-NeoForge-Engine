package com.epicskydex.server_engine_1_21_1_neoforge.mixin.verify;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.Level;
import net.minecraft.world.entity.raid.Raids;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import net.minecraft.world.ticks.LevelTicks;
import org.spongepowered.asm.mixin.Mixin;

/**
 * A mixin that changes nothing, and exists only to be handed the classes it targets.
 *
 * <h2>What it is for</h2>
 * Mixin calls {@code IMixinConfigPlugin.postApply} with the target {@link org.objectweb.asm.tree.ClassNode}
 * after applying a mixin to it — but only for classes this config actually mixes into. Declaring a
 * do-nothing mixin against each class that carries an engine call site is what gets
 * {@link com.epicskydex.server_engine_1_21_1_neoforge.guard.CallSiteVerifier} a look at the real,
 * post-mixin bytecode of those classes, using nothing but documented API and without re-running any
 * transformer over a class Mixin has already finished with.
 * <p>
 * The class body is empty and must stay empty. Nothing is merged, no field is added, no method is
 * touched; the only effect on the server is that each target passes through {@code postApply} once
 * at load time.
 *
 * <h2>Priority</h2>
 * Mixins apply in ascending priority order, so a high number applies late and the node handed to
 * {@code postApply} already contains everyone else's work. At 5000 this lands well after the
 * optimizers that matter — Lithium and C2ME both sit near the 1000–1100 default — but it is not a
 * guarantee: a mod using a higher priority still applies afterwards and would not be seen. That is
 * the honest limit of this check, and it is why the engine's runtime counters remain the final
 * word on whether a call site actually executed.
 *
 * <h2>Why one class and not seven</h2>
 * A mixin with no members imposes no requirements on its targets, so it can legally target all of
 * them at once, and {@code postApply} is still called once per target. Near-identical files per target
 * would say nothing extra.
 */
@Mixin(
        value = {
            ServerChunkCache.class,
            ServerLevel.class,
            Level.class,
            MinecraftServer.class,
            Entity.class,
            PathNavigation.class,
            ChunkMap.class,
            // The POI level-wide state checks. SectionStorage carries the getOrLoad check and
            // PoiManager is its only subclass, so both are listed: the check lives in the
            // superclass bytecode, and a mod overriding getOrLoad on PoiManager would leave the
            // superclass intact and the check unreached. Two entries, because "the call is in the
            // class" and "the call runs" are different questions and only the first is checkable
            // here.
            PoiManager.class,
            SectionStorage.class,
            // The other three level-wide structures mob AI reaches (StructureCheck, Raids, LevelTicks).
            StructureCheck.class,
            Raids.class,
            LevelTicks.class
        },
        targets = "net.minecraft.server.level.ServerChunkCache$MainThreadExecutor",
        priority = 5000)
public abstract class MixinCallSiteWitness {}
