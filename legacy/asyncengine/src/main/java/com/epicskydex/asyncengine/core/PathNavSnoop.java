package com.epicskydex.asyncengine.core;

import net.minecraft.core.BlockPos;

// Implemented onto PathNavigation by MixinPathNavigation. Lets CrowdPrecompute peek at
// the throttle state without an accessor mixin per field.
public interface PathNavSnoop {

    boolean asyncengine$wantsPrecompute();

    BlockPos asyncengine$target();

    int asyncengine$reach();
}
