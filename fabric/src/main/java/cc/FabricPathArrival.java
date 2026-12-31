package cc;

import java.util.function.BooleanSupplier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;

/** Access to the completion condition of one Fabric-owned native path. */
public interface FabricPathArrival {
    static FabricPathArrival of(Path path) {
        return (FabricPathArrival) (Object) path;
    }

    void cc$requireArrival(BooleanSupplier arrival);
    void cc$offsetFinalWaypoint(Entity actor, Vec3 offset, BooleanSupplier owned);
    void cc$releaseArrival();
}
