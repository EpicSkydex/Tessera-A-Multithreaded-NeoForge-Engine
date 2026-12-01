package com.epicskydex.asyncengine.mixin;

import com.epicskydex.asyncengine.core.AsyncRegionScheduler;
import com.epicskydex.asyncengine.core.DeferredSpawnQueue;
import com.epicskydex.asyncengine.core.ModCompatRegistry;
import com.epicskydex.asyncengine.core.ThreadContext;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.reflect.Method;
import java.util.function.Consumer;

@Mixin(value = ServerLevel.class, priority = 500)
public abstract class MixinServerLevel {

    private static volatile Method ASYNC_CALL_ENTITY_TICK_BATCH = null;
    private static volatile boolean ASYNC_LOOKUP_DONE = false;

    @Redirect(
        method = "tick(Ljava/util/function/BooleanSupplier;)V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/EntityTickList;forEach(Ljava/util/function/Consumer;)V"
        )
    )
    private void asyncEngine_overwriteEntityTicking(EntityTickList tickList, Consumer<Entity> consumer) {
        if (ModCompatRegistry.DEFER_ENTITY_TICKING_TO_ASYNC) {
            delegateToAsyncMod(tickList, consumer);
            return;
        }
        AsyncRegionScheduler.tickEntitiesParallel((ServerLevel)(Object) this, tickList, consumer);
    }

    @Inject(
        method = "addFreshEntity(Lnet/minecraft/world/entity/Entity;)Z",
        at = @At("HEAD"),
        cancellable = true
    )
    private void asyncEngine_deferEntitySpawn(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (!ThreadContext.isAsyncWorker()) return;
        DeferredSpawnQueue.enqueue((ServerLevel)(Object) this, entity);
        cir.setReturnValue(true);
        cir.cancel();
    }

    private void delegateToAsyncMod(EntityTickList tickList, Consumer<Entity> consumer) {
        if (!ASYNC_LOOKUP_DONE) {
            synchronized (MixinServerLevel.class) {
                if (!ASYNC_LOOKUP_DONE) {
                    try {
                        Class<?> pp = Class.forName("com.axalotl.async.common.ParallelProcessor");
                        ASYNC_CALL_ENTITY_TICK_BATCH = pp.getMethod(
                            "callEntityTickBatch", EntityTickList.class, Consumer.class
                        );
                    } catch (Exception ignored) {}
                    ASYNC_LOOKUP_DONE = true;
                }
            }
        }
        if (ASYNC_CALL_ENTITY_TICK_BATCH != null) {
            try {
                ASYNC_CALL_ENTITY_TICK_BATCH.invoke(null, tickList, consumer);
                return;
            } catch (Exception ignored) {}
        }
        tickList.forEach(consumer);
    }
}

