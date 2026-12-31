package cc;

import java.util.Optional;
import java.util.function.BooleanSupplier;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;

/** Prevents passive collection by the actor while its exact native pickup is pending. */
public interface FabricPickupReservation {
    static FabricPickupReservation of(Villager actor) {
        return (FabricPickupReservation) actor;
    }

    Optional<Runnable> cc$reservePickup(ItemEntity item, long cutoff, BooleanSupplier current);

    record Hold(ItemEntity item, long cutoff, BooleanSupplier current) {
        public boolean active(long tick) {
            return tick < cutoff && !item.isRemoved() && current.getAsBoolean();
        }
    }
}
