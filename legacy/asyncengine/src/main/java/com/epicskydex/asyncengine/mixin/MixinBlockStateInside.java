package com.epicskydex.asyncengine.mixin;

import com.epicskydex.asyncengine.core.InsideEffectRelay;
import com.epicskydex.asyncengine.core.ThreadContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = BlockBehaviour.BlockStateBase.class, priority = 9999)
public abstract class MixinBlockStateInside {

    @Shadow public abstract Block getBlock();

    // v20 wrapped the call site in Entity#checkInsideBlocks - that selector matched
    // nothing at runtime (0 targets, instant boot crash). Hooking the callee instead
    // of the caller is name-stable and also catches mods invoking state.entityInside()
    // directly instead of going through the vanilla loop.
    @Inject(method = "entityInside", at = @At("HEAD"), cancellable = true)
    private void asyncengine_gateInsideEffects(Level level, BlockPos pos, Entity entity, CallbackInfo ci) {
        if (!ThreadContext.shouldBuffer()) return;
        if (!(level instanceof ServerLevel sl)) return;
        if (!InsideEffectRelay.shouldDefer(this.getBlock())) return;
        // pos is usually the iteration's MutableBlockPos - copy it, otherwise every
        // queued entry ends up pointing at whatever block the loop visited last.
        InsideEffectRelay.enqueue(sl, pos.immutable(), (BlockState) (Object) this, entity);
        ci.cancel();
        // drain happens on main where shouldBuffer() is false, so the re-entry through
        // this inject falls straight through - no loop possible.
    }
}