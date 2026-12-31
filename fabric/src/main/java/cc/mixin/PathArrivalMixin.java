package cc.mixin;

import cc.FabricPathArrival;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import net.minecraft.world.level.pathfinder.Path;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = Path.class, remap = false)
abstract class PathArrivalMixin implements FabricPathArrival {
    @Unique
    private BooleanSupplier cc$requiredArrival;

    @Override
    public void cc$requireArrival(BooleanSupplier arrival) {
        cc$requiredArrival = Objects.requireNonNull(arrival);
    }

    @Override
    public void cc$releaseArrival() {
        cc$requiredArrival = null;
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
