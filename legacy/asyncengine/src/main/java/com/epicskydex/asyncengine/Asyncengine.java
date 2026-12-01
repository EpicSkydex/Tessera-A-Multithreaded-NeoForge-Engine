package com.epicskydex.asyncengine;

import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import com.mojang.logging.LogUtils;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import org.slf4j.Logger;

@Mod(Asyncengine.MODID)
public class Asyncengine {

    public static final String MODID = "asyncengine";
    public static final Logger LOGGER = LogUtils.getLogger();

    public Asyncengine(IEventBus modEventBus, ModContainer modContainer) {
        modContainer.registerConfig(ModConfig.Type.SERVER, AsyncEngineConfig.SPEC, "asyncengine-server.toml");
        LOGGER.info("[AsyncEngine] Initialized - Priority-9999 Mixins active.");
    }
}

