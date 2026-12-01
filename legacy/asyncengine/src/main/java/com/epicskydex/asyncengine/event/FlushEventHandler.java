package com.epicskydex.asyncengine.event;

import com.epicskydex.asyncengine.Asyncengine;
import com.epicskydex.asyncengine.command.AsyncEngineCommand;
import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import com.epicskydex.asyncengine.core.AdaptiveController;
import com.epicskydex.asyncengine.core.AsyncCompatLayer;
import com.epicskydex.asyncengine.core.AsyncRegionScheduler;
import com.epicskydex.asyncengine.core.CpuInfo;
import com.epicskydex.asyncengine.core.CpuMonitor;
import com.epicskydex.asyncengine.core.CpuTopology;
import com.epicskydex.asyncengine.core.ClassWarmup;
import com.epicskydex.asyncengine.core.DeferredRemovalQueue;
import com.epicskydex.asyncengine.core.DeferredSpawnQueue;
import com.epicskydex.asyncengine.core.DeltaBuffer;
import com.epicskydex.asyncengine.core.ModCompatRegistry;
import com.epicskydex.asyncengine.core.SuspendedEntityRegistry;
import com.epicskydex.asyncengine.core.SyncEntityRegistry;
import com.epicskydex.asyncengine.core.TelemetrySystem;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.ArrayList;

@EventBusSubscriber(modid = Asyncengine.MODID)
public class FlushEventHandler {

    private static long tickCounter = 0;

    private FlushEventHandler() {}

    @SubscribeEvent
    public static void onServerStarting(ServerStartingEvent event) {
        AsyncCompatLayer.registerMainThread(Thread.currentThread());
        ModCompatRegistry.initialize();
        SyncEntityRegistry.initialize(new ArrayList<>(AsyncEngineConfig.SYNCHRONIZED_ENTITIES.get()));
        Asyncengine.LOGGER.info("[AsyncEngine] Server starting. Main thread: '{}'", Thread.currentThread().getName());
        CpuInfo.detect();
        CpuMonitor.init();
        CpuMonitor.clearWorkers();
        ClassWarmup.run(new ArrayList<>(AsyncEngineConfig.WARMUP_CLASSES.get()));
        AsyncRegionScheduler.initPool();
        Asyncengine.LOGGER.info("[AsyncEngine] {}.", CpuTopology.summary());
        SyncEntityRegistry.scanAllTypes(event.getServer());
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        AsyncEngineCommand.register(event.getDispatcher());
        Asyncengine.LOGGER.info("[AsyncEngine] /asyncengine command registered.");
    }

    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent event) {
        AsyncRegionScheduler.shutdown();
        DeferredSpawnQueue.flush();
        DeferredRemovalQueue.flush();
        DeltaBuffer.clearAll();
        AsyncCompatLayer.clearCache();
        AdaptiveController.reset();
        TelemetrySystem.reset();
        CpuMonitor.reset();
        CpuMonitor.clearWorkers();
        int suspended = SuspendedEntityRegistry.count();
        if (suspended > 0) {
            Asyncengine.LOGGER.warn("[AsyncEngine] {} entities were suspended at server stop.", suspended);
        }
        SuspendedEntityRegistry.clearAll();
        SyncEntityRegistry.saveCache();
        Asyncengine.LOGGER.info("[AsyncEngine] Cleanup complete.");
    }

    @SubscribeEvent
    public static void onServerTickPre(ServerTickEvent.Pre event) {
        CpuMonitor.onTickStart();
    }

    @SubscribeEvent
    public static void onServerTickPost(ServerTickEvent.Post event) {
        tickCounter++;
        try {
            DeltaBuffer.flushAll();
        } catch (Exception e) {
            Asyncengine.LOGGER.error("[AsyncEngine] Flush error: {}", e.getMessage(), e);
        }
        TelemetrySystem.onTickEnd(tickCounter);
        CpuMonitor.onTickEnd();
    }
}

