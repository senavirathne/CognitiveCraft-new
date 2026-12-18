package cc;

import cc.contract.Ports.Player;
import cc.contract.Types.*;
import java.util.*;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

public final class FabricPlayer implements Player {
    private final UUID world;
    private final Map<ServerPlayer,PrincipalSource> players=new IdentityHashMap<>();
    private long epoch;
    App app;
    FabricPlayer(UUID world){this.world=world;}
    void join(ServerPlayer player){
        var source=new PrincipalSource(world,player.getUUID(),++epoch,Host.SERVER);
        players.put(player,source);
        app.connect(source);
    }
    void leave(ServerPlayer player){
        var source=players.remove(player);
        if(source!=null)app.disconnect(source);
    }
    PrincipalSource who(ServerPlayer player){return players.get(player);}
    public boolean receive(PrincipalSource source,Envelope input){
        return source!=null&&app.receive(source,input);
    }
    public List<UUID> suggest(PrincipalSource source,boolean cancellable){
        return source==null?List.of():app.suggest(source,cancellable);
    }
    public void reply(PrincipalSource recipient,String message){
        players.forEach((player,who)->{
            if(who.equals(recipient))player.sendSystemMessage(Component.literal(message));
        });
    }
}
