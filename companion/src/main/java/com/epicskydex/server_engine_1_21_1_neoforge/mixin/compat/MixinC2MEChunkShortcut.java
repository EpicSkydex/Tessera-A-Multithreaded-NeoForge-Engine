package com.epicskydex.server_engine_1_21_1_neoforge.mixin.compat;

import com.bawnorton.mixinsquared.TargetHandler;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.neoforged.neoforge.tessera.Tessera;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Takes owned chunk reads back from C2ME's off-thread shortcut, so ownership governs them again.
 * <p>
 * This is not a crash fix. Nothing here was failing — which is precisely what made it expensive to
 * find.
 * <p>
 * {@code ServerChunkCache.getChunk} carries the engine's region-ownership fast path: a worker
 * reading a chunk its own region owns answers from the visible chunk map directly, because handing
 * the read to the server thread deadlocks — that thread is parked at the tick barrier waiting for
 * this very worker. C2ME's chunk-system rewrite injects its own shortcut at the <i>head</i> of the
 * same method:
 *
 * <pre>
 * if (Thread.currentThread() != this.mainThread) {
 *     ChunkHolder holder = getVisibleChunkIfPresent(...);
 *     if (holder != null) { ...; cir.setReturnValue(chunk); }   // cancels the method
 * }
 * </pre>
 *
 * Every region worker satisfies that condition, so for any resident chunk C2ME answers first and
 * cancels the method before a single line of the engine's fast path executes. The result is
 * correct — C2ME's shortcut reads the same visible chunk map the engine's does — and it is
 * completely invisible: no ownership check runs, no counter moves. A modpack run with Lithium's
 * competing {@code @Overwrite} already disabled, 6319 region ticks executed, still reported
 * <i>zero</i> owned chunk reads where the clean room reports over a billion. That is not a quiet
 * success. It is the instrument switched off, and this project's standing rule is that a null
 * result from an unvalidated detector is worth nothing.
 * <p>
 * <b>What this does.</b> For a chunk the caller <i>owns</i>, C2ME's handler is cancelled, so the
 * vanilla body — and therefore the engine's fast path — runs and is counted. For every other
 * off-thread read, C2ME's shortcut is left exactly as it was; its own worldgen and IO threads are
 * not affected, and its optimisation is not removed from the paths it was written for.
 * <p>
 * <b>Why this is behaviour-preserving.</b> Both paths answer from
 * {@code getVisibleChunkIfPresent}. On a hit, the engine's path returns the same chunk and
 * additionally caches it under the region claim. On a miss, C2ME falls through to the vanilla body
 * and the engine's path falls through to the same blocking hand-off, so the two agree. Where they
 * differ, the engine's path is the more conservative of the two: it uses
 * {@code getChunkIfPresent}, which never schedules generation from a worker, where C2ME's calls
 * {@code scheduleChunkGenerationTask}.
 *
 * @see Tessera#reclaimsChunkShortcut(net.minecraft.world.level.Level, int, int)
 */
@Mixin(value = ServerChunkCache.class, priority = 1500)
public abstract class MixinC2MEChunkShortcut {
    @Shadow
    @Final
    public ServerLevel level;

    /**
     * The same field C2ME's handler tests. Shadowed rather than inferred: this shim injects at the
     * <i>head</i> of that handler, which is before C2ME's own off-thread check, so without
     * repeating the check the shim would also fire for the server thread — where C2ME's shortcut is
     * inert and {@code getChunk} takes its main-thread branch anyway. Counting those would inflate
     * the reclaim count with calls that were never bypassed in the first place, which is the same
     * class of mistake as a silent detector, only louder.
     */
    @Shadow
    @Final
    Thread mainThread;

    @Inject(
            method = "@MixinSquared:Handler",
            at = @At("HEAD"),
            cancellable = true,
            require = 1)
    @TargetHandler(
            mixin = "com.ishland.c2me.rewrites.chunksystem.mixin.MixinServerChunkManager",
            name = "shortcutGetChunk")
    private void serverengine$reclaimOwnedRead(
            int chunkX,
            int chunkZ,
            ChunkStatus status,
            boolean load,
            CallbackInfoReturnable<ChunkAccess> getChunkCallback,
            CallbackInfo ci) {
        if (Thread.currentThread() != this.mainThread
                && Tessera.reclaimsChunkShortcut(this.level, chunkX, chunkZ)) {
            // Cancels C2ME's handler, not getChunk itself: their setReturnValue never runs, so the
            // vanilla body continues into the engine's ownership fast path.
            ci.cancel();
        }
    }
}
