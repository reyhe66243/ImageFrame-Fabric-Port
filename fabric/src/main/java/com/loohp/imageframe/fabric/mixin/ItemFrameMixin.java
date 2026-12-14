package com.loohp.imageframe.fabric.mixin;

import com.loohp.imageframe.fabric.FabricImageMapManager;
import com.loohp.imageframe.fabric.listeners.FabricEventsRegistrar;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ItemFrame.class)
public class ItemFrameMixin {

    @Redirect(
            method = "dropItem(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;Z)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/decoration/ItemFrame;getItem()Lnet/minecraft/world/item/ItemStack;")
    )
    private ItemStack imageframe$redirectDropItemGetItem(ItemFrame self) {
        ItemStack current = self.getItem();
        if (self.level() instanceof ServerLevel serverLevel) {
            return FabricEventsRegistrar.handleCombinedFrameDrop(self, serverLevel, current);
        }
        return current;
    }

    @Inject(
            method = "dropItem(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;Z)V",
            at = @At("TAIL")
    )
    private void imageframe$afterDropItem(ServerLevel level, Entity entity, boolean dropSelf, CallbackInfo ci) {
        if (!dropSelf) {
            ItemFrame self = (ItemFrame) (Object) this;
            if (self.isAlive() && FabricImageMapManager.getInstance().isInvisibleFrame(self.getUUID())) {
                FabricImageMapManager.getInstance().updateInvisibleItemFrame(self);
            }
        }
    }

    @Inject(
            method = "getPickResult()Lnet/minecraft/world/item/ItemStack;",
            at = @At("RETURN"),
            cancellable = true
    )
    private void imageframe$afterGetPickResult(CallbackInfoReturnable<ItemStack> cir) {
        if (((ItemFrame) (Object) this).level() instanceof ServerLevel) {
            ItemStack replacement = FabricEventsRegistrar.handleCombinedFramePick(cir.getReturnValue());
            if (replacement != null) {
                cir.setReturnValue(replacement);
            }
        }
    }
}
