package com.epicskydex.asyncengine.mixin;

import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import com.epicskydex.asyncengine.core.DeltaBuffer;
import com.epicskydex.asyncengine.core.ThreadContext;
import com.epicskydex.asyncengine.core.ThreadContextRandomSource;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = Level.class, priority = 9999)
public abstract class MixinLevel {

    @Shadow @Final @Mutable protected RandomSource random;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void asyncengine_wrapLevelRandom(CallbackInfo ci) {
        if (!(this.random instanceof ThreadContextRandomSource)) {
            this.random = new ThreadContextRandomSource(this.random);
        }
    }

    @Inject(method = "getRandom", at = @At("HEAD"), cancellable = true)
    private void asyncengine_workerThreadRandom(CallbackInfoReturnable<RandomSource> cir) {
        if (ThreadContext.isAsyncWorker()) {
            cir.setReturnValue(ThreadContext.getWorkerRandom());
        }
    }

    @Inject(method = "getProfiler", at = @At("HEAD"), cancellable = true)
    private void asyncengine_workerThreadProfiler(CallbackInfoReturnable<ProfilerFiller> cir) {
        if (ThreadContext.isAsyncWorker()) {
            cir.setReturnValue(InactiveProfiler.INSTANCE);
        }
    }

    @Inject(
        method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Z",
        at = @At("HEAD"), cancellable = true
    )
    private void asyncengine_interceptSetBlock(
        BlockPos pos, BlockState state, int flags,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (ThreadContext.shouldPassThrough()) return;
        if (!ThreadContext.shouldBuffer()) return;
        if (!AsyncEngineConfig.BUFFER_BLOCK_UPDATES.get()) return;
        Level self = (Level)(Object) this;
        if (self.isClientSide() || !(self instanceof ServerLevel sl)) return;
        DeltaBuffer.get(sl).bufferBlockUpdate(pos, state, flags);
        cir.setReturnValue(true);
        cir.cancel();
    }

    @Inject(
        method = "neighborChanged(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/core/BlockPos;)V",
        at = @At("HEAD"), cancellable = true
    )
    private void asyncengine_interceptNeighborChanged(
        BlockPos pos, net.minecraft.world.level.block.Block block, BlockPos fromPos,
        CallbackInfo ci
    ) {
        if (ThreadContext.shouldPassThrough()) return;
        if (!ThreadContext.shouldBuffer()) return;
        if (!AsyncEngineConfig.BUFFER_NEIGHBOR_UPDATES.get()) return;
        Level self = (Level)(Object) this;
        if (self.isClientSide() || !(self instanceof ServerLevel sl)) return;
        DeltaBuffer.get(sl).bufferNeighborUpdate(pos, fromPos);
        ci.cancel();
    }
}

