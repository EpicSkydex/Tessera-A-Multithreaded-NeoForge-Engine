package com.epicskydex.asyncengine.mixin;

import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import com.epicskydex.asyncengine.core.DeltaBuffer;
import com.epicskydex.asyncengine.core.ReadCacheUtil;
import com.epicskydex.asyncengine.core.ThreadContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = Level.class, priority = 9999)
public abstract class MixinLevelRead {

    @Inject(method = "getBlockState", at = @At("HEAD"), cancellable = true)
    private void asyncEngine_readThroughGetBlockState(
        BlockPos pos, CallbackInfoReturnable<BlockState> cir
    ) {
        if (!ThreadContext.shouldBuffer()) return;
        if (!AsyncEngineConfig.BUFFER_BLOCK_UPDATES.get()) return;

        Level self = (Level)(Object) this;
        if (self.isClientSide() || !(self instanceof ServerLevel sl)) return;

        int cacheSize = AsyncEngineConfig.READ_CACHE_SIZE_PER_WORKER.get();

        if (cacheSize > 0) {
            BlockPos immutable = pos.immutable();

            if (ReadCacheUtil.containsKey(immutable)) {
                BlockState cached = ReadCacheUtil.get(immutable);
                if (cached != null) {
                    cir.setReturnValue(cached);
                    cir.cancel();
                }
                return;
            }

            BlockState buffered = DeltaBuffer.get(sl).getBufferedBlockState(immutable);
            ReadCacheUtil.put(immutable, buffered);

            if (buffered != null) {
                cir.setReturnValue(buffered);
                cir.cancel();
            }
        } else {
            BlockState buffered = DeltaBuffer.get(sl).getBufferedBlockState(pos);
            if (buffered != null) {
                cir.setReturnValue(buffered);
                cir.cancel();
            }
        }
    }
}

