package ru.shrinkingworld.mixin;

import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import ru.shrinkingworld.ShrinkingWorldMod;

/**
 * Applies the moving ceiling to server-side Overworld build-height checks.
 * Terrain-cleanup writes temporarily retain vanilla bounds so the mod can
 * remove blocks above its own logical ceiling.
 */
@Mixin(LevelHeightAccessor.class)
public interface LevelHeightAccessorMixin {
    @Inject(method = "isOutsideBuildHeight(I)Z", at = @At("HEAD"), cancellable = true)
    private void shrinkingworld$applyMovingCeilingOutside(int y, CallbackInfoReturnable<Boolean> cir) {
        Object self = this;
        if (self instanceof Level level && !level.isClientSide()
                && level.dimension().equals(Level.OVERWORLD)
                && !ShrinkingWorldMod.isTerrainCleanupWrite()) {
            cir.setReturnValue(y < level.getMinY()
                    || y > ShrinkingWorldMod.getCurrentHeight(level.getGameTime()));
        }
    }

    @Inject(method = "isInsideBuildHeight(I)Z", at = @At("HEAD"), cancellable = true)
    private void shrinkingworld$applyMovingCeilingInside(int y, CallbackInfoReturnable<Boolean> cir) {
        Object self = this;
        if (self instanceof Level level && !level.isClientSide()
                && level.dimension().equals(Level.OVERWORLD)
                && !ShrinkingWorldMod.isTerrainCleanupWrite()) {
            cir.setReturnValue(y >= level.getMinY()
                    && y <= ShrinkingWorldMod.getCurrentHeight(level.getGameTime()));
        }
    }
}
