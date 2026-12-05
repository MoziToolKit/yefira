package com.mozi1924.yefira.mixin;

import com.mozi1924.yefira.network.WebSocketServerManager;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Level.class)
public abstract class LevelMixin {

    @Inject(
        method = "blockEntityChanged(Lnet/minecraft/core/BlockPos;)V",
        at = @At("TAIL")
    )
    private void yefira$onBlockEntityChanged(BlockPos pos, CallbackInfo ci) {
        WebSocketServerManager.getInstance().onBlockEntityMutated((Level) (Object) this, pos);
    }
}
