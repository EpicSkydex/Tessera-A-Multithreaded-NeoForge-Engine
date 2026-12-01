package com.epicskydex.asyncengine.mixin;

import com.epicskydex.asyncengine.core.DeferredRemovalQueue;
import com.epicskydex.asyncengine.core.ThreadContext;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = Entity.class, priority = 900)
public abstract class MixinEntity {

    @Inject(
        method = "setRemoved(Lnet/minecraft/world/entity/Entity$RemovalReason;)V",
        at = @At("HEAD"),
        cancellable = true
    )
    private void asyncEngine_deferRemovalFromWorkerThread(
            Entity.RemovalReason reason,
            CallbackInfo ci) {

        if (!ThreadContext.isAsyncWorker()) {
            return;
        }

        Entity self = (Entity)(Object) this;

        if (self.isRemoved()) {
            ci.cancel();
            return;
        }

        DeferredRemovalQueue.enqueue(self, reason);
        ci.cancel();
    }
}

