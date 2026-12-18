package cc;

import cc.contract.Ports.Player;
import cc.contract.Types.*;
import java.util.*;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

public final class FabricPlayer implements Player {
    private final UUID world;
    // Keyed by connection, because respawn replaces the ServerPlayer and hands it the same connection.
    private final Map<ServerGamePacketListenerImpl,PrincipalSource> players=new IdentityHashMap<>();
    private long epoch;
    App app;
    FabricPlayer(UUID world){this.world=world;}
    void join(ServerGamePacketListenerImpl connection){
        var source=new PrincipalSource(world,connection.getPlayer().getUUID(),++epoch,Host.SERVER);
        players.put(connection,source);
        app.connect(source);
    }
    void leave(ServerGamePacketListenerImpl connection){
        var source=players.remove(connection);
        if(source!=null)app.disconnect(source);
    }
    PrincipalSource who(ServerPlayer player){return player==null?null:players.get(player.connection);}
    public boolean receive(PrincipalSource source,Envelope input){
        return source!=null&&app.receive(source,input);
    }
    public List<UUID> suggest(PrincipalSource source,boolean cancellable){
        return source==null?List.of():app.suggest(source,cancellable);
    }
    public void reply(PrincipalSource recipient,String message){
        players.forEach((connection,who)->{
            if(who.equals(recipient))connection.getPlayer().sendSystemMessage(Component.literal(message));
        });
    }
}
