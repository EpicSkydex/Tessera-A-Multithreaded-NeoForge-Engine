package com.epicskydex.asyncengine.compat;

import net.minecraft.world.level.block.entity.BlockEntity;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.reflect.Field;

public final class CreateKineticAffinity {

    private static final Logger LOGGER = LogManager.getLogger("AsyncEngine|KineticAffinity");

    // 0 = unresolved, 1 = available, 2 = unavailable
    private static volatile int state = 0;
    private static Class<?> kineticBeClass;
    private static Field networkField;

    public static boolean available() {
        if (state == 0) resolve();
        return state == 1;
    }

    private static synchronized void resolve() {
        if (state != 0) return;
        try {
            kineticBeClass = Class.forName("com.simibubi.create.content.kinetics.base.KineticBlockEntity");
            networkField = kineticBeClass.getDeclaredField("network");
            networkField.setAccessible(true);
            state = 1;
            LOGGER.info("[AsyncEngine] Create detected - kinetic network affinity active.");
        } catch (ClassNotFoundException absent) {
            state = 2; // no Create on this server, nothing to group
        } catch (Exception ex) {
            state = 2;
            LOGGER.warn("[AsyncEngine] Create present but KineticBlockEntity.network not resolvable ({}). "
                + "Network affinity disabled - re-check this after Create updates.", ex.toString());
        }
    }

    // Network id of a kinetic BE, or null if not kinetic / no network assigned yet.
    // Reflection instead of a compileOnly dep: pulling create+flywheel+ponder into the
    // moddev classpath for one Long field is not worth the gradle pain. One cached
    // Field.get per Create-BE per tick, and only while affinity grouping runs.
    public static Long networkIdOf(BlockEntity be) {
        if (state != 1 || be == null || !kineticBeClass.isInstance(be)) return null;
        try {
            return (Long) networkField.get(be);
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    private CreateKineticAffinity() {}
}
