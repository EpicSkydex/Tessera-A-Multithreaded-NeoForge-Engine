package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.Asyncengine;

import java.util.List;

public final class ClassWarmup {

    public static void run(List<String> classNames) {
        if (classNames == null || classNames.isEmpty()) return;
        ClassLoader loader = ClassWarmup.class.getClassLoader();
        int loaded = 0;
        int missing = 0;
        for (String name : classNames) {
            if (name == null || name.isBlank()) continue;
            try {
                Class.forName(name.trim(), true, loader);
                loaded++;
            } catch (Throwable t) {
                missing++;
            }
        }
        Asyncengine.LOGGER.info(
            "[AsyncEngine|Warmup] Pre-loaded {} class(es) on the main thread ({} not present in this pack).",
            loaded, missing
        );
    }

    private ClassWarmup() {}
}
