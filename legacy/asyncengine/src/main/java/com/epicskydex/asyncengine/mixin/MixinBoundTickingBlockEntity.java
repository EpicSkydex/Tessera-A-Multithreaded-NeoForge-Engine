package com.epicskydex.asyncengine.mixin;

import com.epicskydex.asyncengine.core.BlockEntityProfiler;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.world.level.chunk.LevelChunk$BoundTickingBlockEntity")
public abstract class MixinBoundTickingBlockEntity {

    @Inject(method = "tick", at = @At("HEAD"), require = 0, expect = 0)
    private void asyncengine$beStart(CallbackInfo ci) {
        if (BlockEntityProfiler.isEnabled()) {
            BlockEntityProfiler.begin();
        }
    }

    @Inject(method = "tick", at = @At("RETURN"), require = 0, expect = 0)
    private void asyncengine$beEnd(CallbackInfo ci) {
        if (BlockEntityProfiler.isEnabled()) {
            TickingBlockEntity self = (TickingBlockEntity) (Object) this;
            BlockEntityProfiler.end(self.getType(), self.getPos());
        }
    }
}
