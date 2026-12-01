package com.epicskydex.asyncengine.core;

import net.minecraft.util.RandomSource;

public final class ThreadContext {

    public enum Type {
        MAIN_THREAD,
        ASYNC_ENGINE_WORKER,
        FOREIGN_ASYNC,
        FOREIGN_BUFFERED,
        UNKNOWN
    }

    private static final ThreadLocal<Type>         CONTEXT       = ThreadLocal.withInitial(() -> Type.UNKNOWN);
    private static final ThreadLocal<Integer>      REGION_ID     = ThreadLocal.withInitial(() -> -1);

    private static final ThreadLocal<RandomSource> WORKER_RANDOM = ThreadLocal.withInitial(RandomSource::create);

    public static void setMainThread()              { CONTEXT.set(Type.MAIN_THREAD); }
    public static void setAsyncWorker(int regionId) { CONTEXT.set(Type.ASYNC_ENGINE_WORKER); REGION_ID.set(regionId); }
    public static void setForeignAsync()            { CONTEXT.set(Type.FOREIGN_ASYNC); }
    public static void setForeignBuffered()         { CONTEXT.set(Type.FOREIGN_BUFFERED); }

    // Leaving the worker context also discards this thread's per-worker read cache. The
    // cache mirrors the DeltaBuffer's pending writes against the world frozen for *this*
    // task; pool threads are reused across regions and ticks, so without this a later task
    // would serve buffered states that were already flushed (or superseded) ticks ago.
    // reset() is the one funnel every worker task passes through in its finally block,
    // so clearing here covers every present and future async-worker site by construction.
    public static void reset()                      { CONTEXT.set(Type.UNKNOWN); REGION_ID.set(-1); ReadCacheUtil.clearCache(); }

    public static Type         current()           { return CONTEXT.get(); }
    public static boolean      isMainThread()      { return CONTEXT.get() == Type.MAIN_THREAD; }
    public static boolean      isAsyncWorker()     { return CONTEXT.get() == Type.ASYNC_ENGINE_WORKER; }
    public static boolean      isForeignAsync()    { return CONTEXT.get() == Type.FOREIGN_ASYNC; }
    public static boolean      isForeignBuffered() { return CONTEXT.get() == Type.FOREIGN_BUFFERED; }
    public static int          currentRegionId()   { return REGION_ID.get(); }
    public static RandomSource getWorkerRandom()   { return WORKER_RANDOM.get(); }

    public static boolean shouldBuffer() {
        Type t = CONTEXT.get();
        return t == Type.ASYNC_ENGINE_WORKER
            || t == Type.FOREIGN_BUFFERED;
    }

    public static boolean shouldPassThrough() {
        return CONTEXT.get() == Type.FOREIGN_ASYNC;
    }

    private ThreadContext() {}
}

