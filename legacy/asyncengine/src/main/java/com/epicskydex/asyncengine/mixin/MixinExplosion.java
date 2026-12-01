package com.epicskydex.asyncengine.mixin;

import com.epicskydex.asyncengine.Asyncengine;
import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import com.epicskydex.asyncengine.core.AsyncRegionScheduler;
import com.epicskydex.asyncengine.core.DeltaBuffer;
import com.epicskydex.asyncengine.core.ThreadContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

@Mixin(value = Explosion.class, priority = 9999)
public abstract class MixinExplosion {

    @Shadow @Final private double x;
    @Shadow @Final private double y;
    @Shadow @Final private double z;

    @Shadow @Final private float radius;
    @Shadow @Final private Level level;

    @Inject(method = "explode", at = @At("HEAD"), cancellable = true)
    private void asyncEngine_interceptExplode(CallbackInfo ci) {
        if (!AsyncEngineConfig.ASYNC_EXPLOSIONS_ENABLED.get()) return;
        if (!ThreadContext.isAsyncWorker()) return;
        if (this.level.isClientSide() || !(this.level instanceof ServerLevel serverLevel)) return;

        java.util.concurrent.ForkJoinPool pool = AsyncRegionScheduler.getPool();
        if (pool == null) return;

        final double cx = this.x;
        final double cy = this.y;
        final double cz = this.z;
        final float power = this.radius;
        final BlockPos center = BlockPos.containing(cx, cy, cz);

        pool.submit(() -> {
            ThreadContext.setAsyncWorker(-2);
            try {
                List<BlockPos> affected = computeBlast(serverLevel, center, power);
                DeltaBuffer.get(serverLevel).bufferExplosionResult(
                    new DeltaBuffer.ExplosionResult(affected, power, center)
                );
                Asyncengine.LOGGER.debug(
                    "[AsyncEngine] Explosion async berechnet: {} Bloecke, Power={}, Zentrum={}",
                    affected.size(), String.format("%.1f", power), center
                );
            } catch (Exception e) {
                Asyncengine.LOGGER.error("[AsyncEngine] Explosion computation failed: {}", e.getMessage(), e);
            } finally {
                ThreadContext.reset();
            }
        });

        ci.cancel();
    }

    private List<BlockPos> computeBlast(ServerLevel level, BlockPos center, float power) {
        List<BlockPos> result = new ArrayList<>();
        int range = (int) Math.ceil(power);

        for (int dx = -range; dx <= range; dx++) {
            for (int dy = -range; dy <= range; dy++) {
                for (int dz = -range; dz <= range; dz++) {
                    if (dx * dx + dy * dy + dz * dz > range * range) continue;

                    BlockPos pos = center.offset(dx, dy, dz);
                    if (level.isOutsideBuildHeight(pos)) continue;

                    BlockState state = level.getBlockState(pos);
                    if (!state.isAir()) {
                        float resistance = state.getBlock().getExplosionResistance();
                        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        if (dist + resistance / 5.0 <= power) {
                            result.add(pos.immutable());
                        }
                    }
                }
            }
        }
        return result;
    }
}

