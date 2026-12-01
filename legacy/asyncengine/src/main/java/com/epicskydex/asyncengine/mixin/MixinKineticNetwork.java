package com.epicskydex.asyncengine.mixin;

import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// targets-string on purpose: keeps Create (and its flywheel/ponder tail) completely off
// the compile classpath. If Create isn't installed the target class never loads and this
// mixin just sits dormant - same pattern as EssentialTweaks.
// Field names verified against create-6.0.10 (members/sources, both public).
@Mixin(targets = "com.simibubi.create.content.kinetics.KineticNetwork", remap = false)
public class MixinKineticNetwork {

    @Shadow(remap = false) public Map<Object, Float> members;
    @Shadow(remap = false) public Map<Object, Float> sources;

    @Inject(method = "<init>", at = @At("TAIL"), remap = false)
    private void asyncengine_hardenNetworkMaps(CallbackInfo ci) {
        if (!AsyncEngineConfig.FORCE_CONCURRENT_KINETIC_MAPS.get()) return;
        // Safety net ONLY. CHM stops structural corruption (resize loops, lost entries,
        // the infinite-iteration hang from the May decompile session) - it does NOT make
        // Create's stress/speed float accumulation atomic. Two threads in the same
        // network still produce garbage stress values. The actual fix is keeping a whole
        // network on one thread -> CreateKineticAffinity. Hence default false.
        if (this.members != null) this.members = new ConcurrentHashMap<>(this.members);
        if (this.sources != null) this.sources = new ConcurrentHashMap<>(this.sources);
    }
}
