package cc.mixin;

import cc.FabricPickupReservation;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Villager.class)
abstract class VillagerPickupMixin implements FabricPickupReservation {
    @Unique
    private Hold cc$pickupHold;

    @Override
    public Optional<Runnable> cc$reservePickup(ItemEntity item, long cutoff, BooleanSupplier current) {
        long tick = item.level().getGameTime();
        if (cutoff <= tick || cc$pickupHold != null && cc$pickupHold.active(tick)) return Optional.empty();
        var hold = new Hold(item, cutoff, current);
        cc$pickupHold = hold;
        return Optional.of(() -> {
            if (cc$pickupHold == hold) cc$pickupHold = null;
        });
    }

    @Inject(method = "pickUpItem", at = @At("HEAD"), cancellable = true)
    private void cc$keepOwnedPickup(ServerLevel level, ItemEntity item, CallbackInfo callback) {
        var hold = cc$pickupHold;
        if (hold == null || hold.item() != item) return;
        if (hold.active(level.getGameTime())) callback.cancel();
        else cc$pickupHold = null;
    }
}
