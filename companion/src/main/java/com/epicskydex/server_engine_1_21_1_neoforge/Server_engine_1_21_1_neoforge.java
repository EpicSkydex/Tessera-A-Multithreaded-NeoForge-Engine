package com.epicskydex.server_engine_1_21_1_neoforge;

import com.epicskydex.server_engine_1_21_1_neoforge.guard.OptimizerGuard;
import com.mojang.logging.LogUtils;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import org.slf4j.Logger;

/**
 * The companion mod to the regionised server engine.
 *
 * <h2>What this mod is, and what it must never become</h2>
 * It carries the parts of the engine that cannot live in the fork: the C2ME compatibility shims in
 * {@code mixin.compat}, the boot-time optimizer guard and bytecode verification in {@code guard},
 * and the live monitor in {@code monitor} and {@code command}. The engine itself is the fork; this
 * exists because a mixin into another mod's injected method needs a mod to live in, and NeoForge
 * does not use mixins.
 * <p>
 * <b>It registers nothing.</b> Not a block, not an item, not a creative tab, not a data component.
 * That is a hard rule rather than an aesthetic one: every registry entry a server adds must exist
 * on the client too, and a client running the ordinary modpack does not have this mod. The MDK
 * boilerplate this class started as registered {@code example_block}, {@code example_item} and a
 * creative tab, and the first real join attempt was refused before it began —
 * "The server send registries with unknown keys". A server-side engine that adds a single registry
 * entry stops being installable on an unmodified client, which defeats the point of it.
 */
@Mod(Server_engine_1_21_1_neoforge.MODID)
public class Server_engine_1_21_1_neoforge {
    public static final String MODID = "server_engine_1_21_1_neoforge";

    private static final Logger LOGGER = LogUtils.getLogger();

    public Server_engine_1_21_1_neoforge(IEventBus modEventBus, ModContainer modContainer) {
        // Refuses to go further if a mod known to rewrite the code this engine patches is
        // installed and has not been explicitly permitted. Thrown from here rather than from the
        // mixin config plugin that first detects it, because an exception out of a plugin surfaces
        // wrapped in mixin machinery several frames from anything an operator can act on, whereas
        // from a mod constructor it arrives as a mod loading error with the report intact.
        OptimizerGuard.enforce();

        LOGGER.info("Server engine companion loaded; compatibility shims, boot guard and live monitor, "
                + "no registry entries");
    }
}
