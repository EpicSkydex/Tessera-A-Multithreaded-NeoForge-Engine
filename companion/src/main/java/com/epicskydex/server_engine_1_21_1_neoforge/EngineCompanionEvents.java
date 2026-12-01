package com.epicskydex.server_engine_1_21_1_neoforge;

import com.epicskydex.server_engine_1_21_1_neoforge.command.TesseraCommand;
import com.epicskydex.server_engine_1_21_1_neoforge.guard.CallSiteVerifier;
import com.epicskydex.server_engine_1_21_1_neoforge.monitor.CpuMonitor;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * Binds the companion mod's two runtime features to the server lifecycle.
 *
 * <h2>Tick timing</h2>
 * MSPT is measured from NeoForge's own pre/post server tick events rather than from a patch inside
 * the fork. That keeps the monitor entirely inside this mod — nothing here requires a line of
 * engine source — and it measures the same interval the server's own tick loop does. It does mean
 * the figure includes every other mod's tick handlers, which is correct: the panel reports what the
 * server spent, not what the engine spent.
 *
 * <h2>Where the call-site verdict is enforced</h2>
 * At {@link ServerAboutToStartEvent}, which is after the classes carrying the protected call sites
 * have been loaded and verified, and before a world exists. Refusing here means the server never
 * ticks with ownership silently unenforced, and nothing has been written to disk yet.
 */
@EventBusSubscriber(modid = Server_engine_1_21_1_neoforge.MODID)
public final class EngineCompanionEvents {
    private EngineCompanionEvents() {}

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        TesseraCommand.register(event.getDispatcher());
    }

    /**
     * Reports what the bytecode check found and refuses to start if a load-bearing call site was
     * removed. See {@link CallSiteVerifier#enforce()} for why this refuses rather than warns.
     */
    @SubscribeEvent
    public static void onServerAboutToStart(ServerAboutToStartEvent event) {
        CallSiteVerifier.enforce();
        CpuMonitor.init();
    }

    @SubscribeEvent
    public static void onServerTickPre(ServerTickEvent.Pre event) {
        CpuMonitor.onTickStart();
    }

    @SubscribeEvent
    public static void onServerTickPost(ServerTickEvent.Post event) {
        CpuMonitor.onTickEnd();
    }

    /**
     * Clears the sampled history and the worker table on shutdown, so a second world in the same
     * JVM — a single-player session, or an integrated test — does not inherit the first one's
     * sparklines and a table of dead thread ids.
     */
    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent event) {
        CpuMonitor.clearWorkers();
        CpuMonitor.reset();
    }
}
