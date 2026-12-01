package com.epicskydex.asyncengine.event;

import com.epicskydex.asyncengine.Asyncengine;
import com.epicskydex.asyncengine.core.DeltaBuffer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.level.ChunkEvent;

@EventBusSubscriber(modid = Asyncengine.MODID)
public class ChunkLifecycleHandler {

    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void onChunkUnload(ChunkEvent.Unload event) {
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) return;

        ChunkPos chunkPos = event.getChunk().getPos();

        int evicted = DeltaBuffer.evictChunk(serverLevel, chunkPos);

        if (evicted > 0) {
            Asyncengine.LOGGER.debug(
                "[AsyncEngine|ChunkSafety] Chunk [{},{}] entladen – " +
                "{} buffer entries discarded (Priority: HIGH, ghost chunk prevention).",
                chunkPos.x, chunkPos.z, evicted
            );
        }
    }
}

