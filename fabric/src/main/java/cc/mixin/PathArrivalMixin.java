package cc.mixin;

import cc.FabricPathArrival;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = Path.class, remap = false)
abstract class PathArrivalMixin implements FabricPathArrival {
    @Unique
    private BooleanSupplier cc$requiredArrival;
    @Unique
    private Entity cc$steeringActor;
    @Unique
    private Vec3 cc$finalOffset;
    @Unique
    private BooleanSupplier cc$steeringOwned;

    @Override
    public void cc$requireArrival(BooleanSupplier arrival) {
        cc$requiredArrival = Objects.requireNonNull(arrival);
    }

    @Override
    public void cc$offsetFinalWaypoint(Entity actor, Vec3 offset, BooleanSupplier owned) {
        cc$steeringActor = Objects.requireNonNull(actor);
        cc$finalOffset = Objects.requireNonNull(offset);
        cc$steeringOwned = Objects.requireNonNull(owned);
    }

    @Override
    public void cc$releaseArrival() {
        cc$requiredArrival = null;
        cc$steeringActor = null;
        cc$finalOffset = null;
        cc$steeringOwned = null;
    }

    @Inject(method = "getEntityPosAtNode", at = @At("RETURN"), cancellable = true, remap = false)
    private void cc$steerBoundFinalWaypoint(Entity actor, int index, CallbackInfoReturnable<Vec3> callback) {
        var path = (Path) (Object) this;
        if (actor == cc$steeringActor && cc$steeringOwned != null && index == path.getNodeCount() - 1
            && cc$steeringOwned.getAsBoolean()) {
            callback.setReturnValue(callback.getReturnValue().add(cc$finalOffset));
        }
    }

    @Inject(method = "advance", at = @At("HEAD"), cancellable = true, remap = false)
    private void cc$keepFinalWaypointUntilArrival(CallbackInfo callback) {
        var path = (Path) (Object) this;
        if (cc$requiredArrival != null && path.getNextNodeIndex() == path.getNodeCount() - 1
            && !cc$requiredArrival.getAsBoolean()) {
            callback.cancel();
        }
    }
}
