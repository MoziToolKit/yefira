package com.mozi1924.yefira.mixin;

import com.mozi1924.yefira.encoder.BlockChangeEntry;
import com.mozi1924.yefira.network.WebSocketServerManager;
import com.mozi1924.yefira.selection.SelectionBox;
import com.mozi1924.yefira.selection.SelectionManager;
import net.minecraft.core.Holder;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ShelfBlockEntity;
import net.minecraft.world.level.gameevent.GameEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ShelfBlockEntity.class)
public abstract class ShelfBlockEntityMixin {

    @Inject(method = "setChanged(Lnet/minecraft/core/Holder$Reference;)V", at = @At("RETURN"))
    private void yefira$onShelfChanged(Holder.Reference<GameEvent> event, CallbackInfo ci) {
        BlockEntity self = (BlockEntity) (Object) this;
        Level level = self.getLevel();
        if (level == null || level.isClientSide()) {
            return;
        }
        SelectionManager selectionManager = SelectionManager.getInstance();
        if (!selectionManager.hasSelection()) {
            return;
        }
        SelectionBox selection = selectionManager.getCurrentSelection();
        if (selectionManager.getDimension() != null
                && level.dimension().equals(selectionManager.getDimension())
                && selection.contains(self.getBlockPos())) {
            BlockChangeEntry change = new BlockChangeEntry(self.getBlockPos().immutable(), self.getBlockState());
            WebSocketServerManager.getInstance().queueDeltaUpdate(selection, change);
        }
    }
}
