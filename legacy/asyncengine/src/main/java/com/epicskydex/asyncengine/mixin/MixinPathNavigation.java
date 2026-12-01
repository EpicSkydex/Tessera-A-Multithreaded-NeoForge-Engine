package com.epicskydex.asyncengine.mixin;

import com.epicskydex.asyncengine.core.CrowdPathCache;
import com.epicskydex.asyncengine.core.PathNavSnoop;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.Path;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Base class mixin -> Ground/Flying/Water/Wall navigations and modded subclasses all
// inherit both the duck and the cache consumption.
@Mixin(PathNavigation.class)
public abstract class MixinPathNavigation implements PathNavSnoop {

    @Shadow @Final protected Mob mob;
    @Shadow @Final protected Level level;
    @Shadow protected Path path;
    @Shadow protected long timeLastRecompute;
    @Shadow protected boolean hasDelayedRecomputation;
    @Shadow private BlockPos targetPos;
    @Shadow private int reachRange;

    @Inject(method = "recomputePath", at = @At("HEAD"), cancellable = true)
    private void asyncengine_consumePrecomputedPath(CallbackInfo ci) {
        if (this.targetPos == null) return;
        Path cached = CrowdPathCache.steal(this.mob, this.targetPos);
        if (cached == null) return;

        // Path was computed against this tick's frozen world, so it's at least as fresh
        // as what vanilla would produce here. Applying it inside the throttle window is
        // fine - the window restarts below, which also self-limits how often the
        // precompute stage picks this mob up again.
        this.path = cached;
        this.timeLastRecompute = this.level.getGameTime();
        this.hasDelayedRecomputation = false;
        ci.cancel();
    }

    @Override
    public boolean asyncengine$wantsPrecompute() {
        return this.targetPos != null && this.hasDelayedRecomputation;
    }

    @Override
    public BlockPos asyncengine$target() {
        return this.targetPos;
    }

    @Override
    public int asyncengine$reach() {
        return this.reachRange;
    }
}
