package ru.shrinkingworld.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import ru.shrinkingworld.ShrinkingWorldMod;

@Mixin(Level.class)
public abstract class LevelMixin {
    @Inject(
            method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private void shrinkingWorld$enforceCeiling(
            BlockPos pos, BlockState state, int flags, int recursionLeft,
            CallbackInfoReturnable<Boolean> cir
    ) {
        Level level = (Level) (Object) this;
        if (level.isClientSide() || !level.dimension().equals(Level.OVERWORLD) || state.isAir()) return;
        if (pos.getY() > ShrinkingWorldMod.getCurrentHeight()) cir.setReturnValue(false);
    }
}
