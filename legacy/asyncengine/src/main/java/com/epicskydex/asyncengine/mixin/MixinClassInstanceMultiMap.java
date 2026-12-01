package com.epicskydex.asyncengine.mixin;

import com.epicskydex.asyncengine.core.ThreadContext;
import net.minecraft.util.ClassInstanceMultiMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collection;
import java.util.concurrent.locks.ReentrantLock;

@Mixin(value = ClassInstanceMultiMap.class, priority = 9999)
public abstract class MixinClassInstanceMultiMap<T> {

    @Unique
    private final ReentrantLock asyncengine_mapLock = new ReentrantLock();

    @Unique
    private static final ThreadLocal<Boolean> asyncengine_inLock = ThreadLocal.withInitial(() -> false);

    @Inject(method = "find", at = @At("HEAD"), cancellable = true)
    private <E extends T> void asyncengine_lockFind(Class<E> clazz, CallbackInfoReturnable<Collection<E>> cir) {
        if (!ThreadContext.isAsyncWorker()) return;
        if (asyncengine_inLock.get()) return;
        asyncengine_mapLock.lock();
        try {
            asyncengine_inLock.set(true);
            @SuppressWarnings("unchecked")
            ClassInstanceMultiMap<T> self = (ClassInstanceMultiMap<T>)(Object) this;
            cir.setReturnValue(self.find(clazz));
        } finally {
            asyncengine_inLock.set(false);
            asyncengine_mapLock.unlock();
        }
    }

    @Inject(method = "add", at = @At("HEAD"), cancellable = true)
    private void asyncengine_lockAdd(T value, CallbackInfoReturnable<Boolean> cir) {
        if (!ThreadContext.isAsyncWorker()) return;
        if (asyncengine_inLock.get()) return;
        asyncengine_mapLock.lock();
        try {
            asyncengine_inLock.set(true);
            @SuppressWarnings("unchecked")
            ClassInstanceMultiMap<T> self = (ClassInstanceMultiMap<T>)(Object) this;
            cir.setReturnValue(self.add(value));
        } finally {
            asyncengine_inLock.set(false);
            asyncengine_mapLock.unlock();
        }
    }

    @Inject(method = "remove", at = @At("HEAD"), cancellable = true)
    private void asyncengine_lockRemove(Object value, CallbackInfoReturnable<Boolean> cir) {
        if (!ThreadContext.isAsyncWorker()) return;
        if (asyncengine_inLock.get()) return;
        asyncengine_mapLock.lock();
        try {
            asyncengine_inLock.set(true);
            @SuppressWarnings("unchecked")
            ClassInstanceMultiMap<T> self = (ClassInstanceMultiMap<T>)(Object) this;
            cir.setReturnValue(self.remove(value));
        } finally {
            asyncengine_inLock.set(false);
            asyncengine_mapLock.unlock();
        }
    }
}

