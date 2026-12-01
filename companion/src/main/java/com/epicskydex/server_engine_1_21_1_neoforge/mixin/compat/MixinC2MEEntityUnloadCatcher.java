package com.epicskydex.server_engine_1_21_1_neoforge.mixin.compat;

import com.bawnorton.mixinsquared.TargetHandler;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.server.level.ChunkMap;
import net.neoforged.neoforge.tessera.Tessera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Teaches C2ME's async entity-unload catcher about region ownership.
 * <p>
 * C2ME injects a thread assertion at the head of {@link ChunkMap#removeEntity}:
 *
 * <pre>
 * if (!this.mainThreadExecutor.isSameThread()) throw new ConcurrentModificationException("Async entity unload");
 * </pre>
 *
 * The assertion is correct for the engine it was written against. Vanilla mutates
 * {@code ChunkMap.entityMap} from the server thread only, so any other thread reaching that code is
 * a genuine bug — and C2ME, which introduces threads of its own, is right to police it. It is
 * simply blind to a third possibility: a region worker that holds a claim and is a legitimate
 * writer. Every entity that despawns on a worker trips it, which is what killed the modpack 28
 * seconds into a run.
 * <p>
 * <b>Why the assertion is widened rather than deleted.</b> Turning the catcher off — through
 * MixinSquared's canceller, or by disabling C2ME's module — would work and would also remove the
 * protection for threads that really are unsafe, in a pack of 212 mods where several run their own
 * pools. Widening it by exactly one case keeps C2ME's guarantee intact for everyone else: the
 * assertion still throws, still at C2ME's call site, still with C2ME's message, for any thread that
 * cannot produce a claim.
 * <p>
 * <b>Why a claim is enough here.</b> {@code removeEntity} mutates the entity-tracking map and
 * broadcasts a removal packet. That map is keyed by entity id, not by position, and it is
 * level-wide by construction — ownership cannot partition it, which is why the engine made it
 * lock-free instead. So the property that makes this mutation safe is not <i>which</i> ground the
 * caller owns but that it is a tick thread operating under the region model at all, rather than a
 * netty handler or a foreign pool that never entered it. Asking for a covering claim would be
 * asking a question the state does not have an answer to.
 *
 * @see Tessera#vouchesForAsyncAccess()
 */
@Mixin(value = ChunkMap.class, priority = 1500)
public class MixinC2MEEntityUnloadCatcher {
    @ModifyExpressionValue(
            method = "@MixinSquared:Handler",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/thread/BlockableEventLoop;isSameThread()Z"),
            require = 1)
    @TargetHandler(
            mixin = "com.ishland.c2me.fixes.general.threading_issues.mixin.asynccatchers.MixinThreadedAnvilChunkStorage",
            name = "preventAsyncEntityUnload")
    private boolean serverengine$acceptRegionWorker(boolean callerIsServerThread) {
        return callerIsServerThread || Tessera.vouchesForAsyncAccess();
    }
}
