package cc;

import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.npc.villager.Villager;

final class FabricWorld {
    private FabricWorld(){}
    // Called on the server thread. Looking up a UUID never loads a chunk.
    static boolean reachable(ServerPlayer player,UUID id){
        var level=player.level();
        return player.isAlive() && !player.isSpectator() && !player.isRemoved()
            && level.getEntity(id) instanceof Villager villager && villager.getUUID().equals(id)
            && villager.level()==level && villager.isAlive() && !villager.isRemoved() && !villager.isBaby()
            && player.isWithinEntityInteractionRange(villager,0.0)
            && player.mayInteract(level,villager.blockPosition()) && player.hasLineOfSight(villager);
    }
}
