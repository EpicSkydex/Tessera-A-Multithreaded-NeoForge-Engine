package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.Asyncengine;
import net.neoforged.fml.ModList;

public class ModCompatRegistry {

    public static boolean ASYNC_MOD_PRESENT = false;

    public static boolean C2ME_PRESENT = false;

    public static boolean SERVER_CORE_PRESENT = false;

    public static boolean MOONRISE_PRESENT = false;

    public static boolean DEFER_ENTITY_TICKING_TO_ASYNC = false;

    public static void initialize() {
        ModList mods = ModList.get();

        ASYNC_MOD_PRESENT = mods.isLoaded("async")
            || mods.isLoaded("mcmt");

        C2ME_PRESENT = mods.isLoaded("c2me")
            || mods.isLoaded("c2me-base");

        SERVER_CORE_PRESENT = mods.isLoaded("servercore");

        MOONRISE_PRESENT = mods.isLoaded("moonrise");

        DEFER_ENTITY_TICKING_TO_ASYNC = ASYNC_MOD_PRESENT;

        Asyncengine.LOGGER.info("[AsyncEngine|ModCompat] Mod detection complete:");
        Asyncengine.LOGGER.info("  Async (AxalotLDev): {} {}", ASYNC_MOD_PRESENT ? "✅ DETECTED" : "❌ not loaded",
            ASYNC_MOD_PRESENT ? "-> Entity ticking delegated to Async" : "");
        Asyncengine.LOGGER.info("  C2ME:               {}", C2ME_PRESENT ? "✅ DETECTED (kompatibel)" : "❌ not loaded");
        Asyncengine.LOGGER.info("  ServerCore:         {}", SERVER_CORE_PRESENT ? "✅ DETECTED (kompatibel)" : "❌ not loaded");
        Asyncengine.LOGGER.info("  Moonrise:           {}", MOONRISE_PRESENT ? "⚠️ DETECTED - known incompatibility with Async!" : "❌ not loaded");

        if (ASYNC_MOD_PRESENT && MOONRISE_PRESENT) {
            Asyncengine.LOGGER.error(
                "[AsyncEngine|ModCompat] WARNING: Async + Moonrise loaded simultaneously! " +
                "This is a known incompatibility in Async itself. " +
                "Erwarte Crashes oder falsches Entity-Verhalten."
            );
        }

        if (DEFER_ENTITY_TICKING_TO_ASYNC) {
            Asyncengine.LOGGER.info(
                "[AsyncEngine|ModCompat] Mode: COOPERATIVE with Async\n" +
                "  Async-Mod:    Entity ticking (parallelism)\n" +
                "  AsyncEngine:  DeltaBuffer, read-through, explosions, telemetry, circuit breaker"
            );
        } else {
            Asyncengine.LOGGER.info(
                "[AsyncEngine|ModCompat] Mode: STANDALONE\n" +
                "  AsyncEngine:  Full control (entity ticking + buffer + telemetry)"
            );
        }
    }
}

