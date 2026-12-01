package com.epicskydex.asyncengine.core;
import com.epicskydex.asyncengine.core.ThreadContext;

import com.epicskydex.asyncengine.Asyncengine;
import com.epicskydex.asyncengine.config.AsyncEngineConfig;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

public class AsyncCompatLayer {

    private static final ConcurrentHashMap<Long, ThreadContext.Type> THREAD_CACHE = new ConcurrentHashMap<>();
    private static volatile Thread mainThread = null;

    private static final String[] SAFE_PREFIXES = {
        "C2ME-", "c2me-",
        "Worker-Main-",
        "Netty-"
    };

    public static void registerMainThread(Thread thread) {
        if (mainThread == null) {
            mainThread = thread;
            ThreadContext.setMainThread();
            Asyncengine.LOGGER.info("[AsyncEngine] Main thread registered: '{}'", thread.getName());
        }
    }

    public static boolean classifyCurrentThread() {
        Thread current = Thread.currentThread();
        long id = current.threadId();

        ThreadContext.Type cached = THREAD_CACHE.get(id);
        if (cached != null) {
            applyType(cached);
            return cached == ThreadContext.Type.FOREIGN_ASYNC
                || cached == ThreadContext.Type.FOREIGN_BUFFERED;
        }

        ThreadContext.Type type = determineType(current);
        THREAD_CACHE.put(id, type);
        applyType(type);
        return type == ThreadContext.Type.FOREIGN_ASYNC
            || type == ThreadContext.Type.FOREIGN_BUFFERED;
    }

    private static ThreadContext.Type determineType(Thread current) {
        String name = current.getName();

        if (name.startsWith("asyncengine-entity-")) {
            return ThreadContext.Type.ASYNC_ENGINE_WORKER;
        }

        if (current == mainThread || name.equals("Server thread") || name.startsWith("main")) {
            return ThreadContext.Type.MAIN_THREAD;
        }

        for (String prefix : SAFE_PREFIXES) {
            if (name.startsWith(prefix)) {
                Asyncengine.LOGGER.debug(
                    "[AsyncEngine] Safe foreign thread '{}' -> FOREIGN_ASYNC (pass-through)", name);
                return ThreadContext.Type.FOREIGN_ASYNC;
            }
        }

        if (AsyncEngineConfig.SKIP_FOREIGN_ASYNC_THREADS.get()) {
            List<? extends String> prefixes = AsyncEngineConfig.KNOWN_ASYNC_THREAD_PREFIXES.get();
            for (String prefix : prefixes) {
                if (name.startsWith(prefix) || name.contains(prefix)) {
                    Asyncengine.LOGGER.debug(
                        "[AsyncEngine] Unsafe foreign thread '{}' -> FOREIGN_BUFFERED " +
                        "(DeltaBuffer as safety net, prefix: '{}')", name, prefix);
                    return ThreadContext.Type.FOREIGN_BUFFERED;
                }
            }
        }

        if (isKnownAsyncModThread(name)) {
            Asyncengine.LOGGER.debug(
                "[AsyncEngine] Async mod thread '{}' detected -> FOREIGN_BUFFERED", name);
            return ThreadContext.Type.FOREIGN_BUFFERED;
        }

        return ThreadContext.Type.UNKNOWN;
    }

    private static void applyType(ThreadContext.Type type) {
        switch (type) {
            case MAIN_THREAD         -> ThreadContext.setMainThread();
            case FOREIGN_ASYNC       -> ThreadContext.setForeignAsync();
            case FOREIGN_BUFFERED    -> ThreadContext.setForeignBuffered();

            default                  -> {}
        }
    }

    public static boolean isKnownAsyncModThread(String name) {

        if (name.startsWith("Async-")) return true;

        if (name.matches("HMT-\\d+")) return true;
        if (name.startsWith("Async-Tick")) return true;

        if (name.startsWith("ServerCore-worker-")) return true;
        return false;
    }

    public static void evictThread(long threadId) { THREAD_CACHE.remove(threadId); }

    public static void clearCache() {
        THREAD_CACHE.clear();
        mainThread = null;
    }
}

