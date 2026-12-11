package ru.shrinkingworld.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import ru.shrinkingworld.ShrinkingWorldMod;

/**
 * Enforces the moving ceiling at the block-state write boundary.
 * Air writes remain allowed so terrain cleanup can remove exposed blocks.
 * This deliberately does not alter build-height predicates or entity movement.
 */
@Mixin(ServerLevel.class)
public abstract class LevelMixin {
    @Inject(
            method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private void shrinkingWorld$enforceCeiling(
            BlockPos pos,
            BlockState state,
            int flags,
            int recursionLeft,
            CallbackInfoReturnable<Boolean> cir
    ) {
        ServerLevel level = (ServerLevel) (Object) this;
        if (!level.dimension().equals(net.minecraft.world.level.Level.OVERWORLD)
                || state.isAir()) {
            return;
        }

        if (pos.getY() > ShrinkingWorldMod.getCurrentHeight(level.getGameTime())) {
            cir.setReturnValue(false);
        }
    }
}
