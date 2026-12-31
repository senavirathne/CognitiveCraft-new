package cc;

import java.util.function.BooleanSupplier;
import net.minecraft.world.level.pathfinder.Path;

/** Access to the completion condition of one Fabric-owned native path. */
public interface FabricPathArrival {
    static FabricPathArrival of(Path path) {
        return (FabricPathArrival) (Object) path;
    }

    void cc$requireArrival(BooleanSupplier arrival);
    void cc$releaseArrival();
}
