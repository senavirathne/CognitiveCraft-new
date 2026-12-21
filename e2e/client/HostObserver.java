package cc;

import cc.contract.Types.*;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.file.*;
import java.util.*;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Separate test mod for a fresh two-client server. Never installed for the main matrix or timing. */
public final class HostObserver implements DedicatedServerModInitializer {
    private final Path witness=Path.of(System.getProperty("cc.observations"));
    private Initializer mod;
    private VarHandle channel;
    private PrincipalSource owner,other;
    private ItemStack[] destination;
    private UUID run;
    private String phase="prefilled";
    private int before;
    private boolean left;
    private Status previous;
    private ServerGamePacketListenerImpl connection;
    private volatile ServerGamePacketListenerImpl leaving;
    private int leaveTicks;

    private static void require(boolean condition){
        if(!condition)throw new IllegalStateException("invalid host observation");
    }

    private void emit(String value){
        try{
            Files.writeString(witness,value+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        }catch(IOException e){throw new IllegalStateException("missing witness",e);}
    }

    public void onInitializeServer(){
        try{
            channel=MethodHandles.privateLookupIn(Initializer.class,MethodHandles.lookup())
                .findVarHandle(Initializer.class,"channel",FabricPlayer.class);
        }catch(ReflectiveOperationException e){throw new IllegalStateException(e);}
        var beforeLeave=Identifier.parse("cc_observer:before_leave");
        var afterTick=Identifier.parse("cc_observer:after_tick");
        var disconnect=ServerPlayConnectionEvents.DISCONNECT;
        disconnect.addPhaseOrdering(beforeLeave,Event.DEFAULT_PHASE);
        // Fabric also raises DISCONNECT on Netty. Inspect the shell only from the server thread.
        disconnect.register(beforeLeave,(handler,server)->leaving=handler);
        var ticks=ServerTickEvents.END_SERVER_TICK;
        ticks.addPhaseOrdering(Event.DEFAULT_PHASE,afterTick);
        ticks.register(afterTick,this::observe);
    }

    // The destination is the real recipient's entire server inventory. Seed only this fresh fixture.
    private int prepare(ServerPlayer a){
        var inventory=a.getInventory();
        if(phase.equals("prefilled")){
            require(inventory.isEmpty());
            inventory.setItem(0,new ItemStack(Items.STICK,2));
        }else{
            require(countAndCompare(a)==2);
            inventory.setItem(0,ItemStack.EMPTY);
        }
        destination=new ItemStack[inventory.getContainerSize()];
        for(int i=0;i<destination.length;i++)destination[i]=inventory.getItem(i).copy();
        return countAndCompare(a);
    }

    private int countAndCompare(ServerPlayer a){
        var inventory=a.getInventory();
        require(inventory.getContainerSize()==destination.length);
        int total=0;
        for(int i=0;i<destination.length;i++){
            var stack=inventory.getItem(i);
            require(ItemStack.matches(destination[i],stack));
            total+=stack.getCount();
        }
        return total;
    }

    private void observe(MinecraftServer server){
        if(phase.equals("done"))return;
        if(mod==null)mod=FabricLoader.getInstance().getEntrypoints("server",DedicatedServerModInitializer.class)
            .stream().filter(Initializer.class::isInstance).map(Initializer.class::cast).findFirst().orElseThrow();
        var player=(FabricPlayer)channel.get(mod);
        var players=server.getPlayerList();
        var a=players.getPlayerByName("ProbeA");
        var b=players.getPlayerByName("ProbeB");
        if(owner==null){
            if(a==null || b==null || player==null || !player.app.ready())return;
            connection=a.connection;
            owner=Objects.requireNonNull(player.who(a));
            other=Objects.requireNonNull(player.who(b));
            require(!owner.principal().equals(other.principal()));
        }
        require(other.equals(player.who(b)));
        var app=player.app;
        var expired=leaving;
        if(!left && phase.equals("reconnect") && (expired!=null || a==null || player.who(a)==null)){
            // Channel closure, host leave and removal from the player list can straddle ticks.
            require(expired==null || expired==connection);
            require(previous!=null && previous.phase()==Phase.ACTIVE && previous.terminal().isEmpty());
            require(previous.run().equals(run) && previous.stages().isEmpty());
            if(expired==null || app.status(owner,run).run()!=null){
                require(++leaveTicks<=3);
                return;
            }
            emit("ACTIVE_AT_LEAVE "+run+" "+previous.trace());
            left=true;
        }
        if(left){
            require(app.status(owner,run).run()==null && app.suggest(owner,false).isEmpty()
                    && app.suggest(owner,true).isEmpty());
            require(expired==connection);
            if(a==null || a.connection==connection || player.who(a)==null)return;
            var next=player.who(a);
            require(next.principal().equals(owner.principal()) && next.epoch()>owner.epoch());
            var s=app.status(next,run);
            if(s.phase()!=Phase.CLOSED)return;
            require(s.terminal().isPresent() && app.suggest(next,false).contains(run));
            emit("RETURNED "+run+" "+s.trace());
            phase="done";
            return;
        }
        require(owner.equals(player.who(a)));
        if(before<0 || destination==null){
            before=phase.equals("reconnect") ? 0 : prepare(a);
            emit("READY "+phase);
        }
        int after=countAndCompare(a);
        if(run==null){
            var active=app.suggest(owner,true);
            if(active.isEmpty())return;
            require(active.size()==1);
            run=active.getFirst();
            var start=app.status(owner,run);
            require(start.phase()==Phase.ACTIVE && start.stages().isEmpty());
        }
        var state=app.status(owner,run);
        previous=state;
        if(state.phase()!=Phase.CLOSED)return;
        require(!phase.equals("reconnect"));
        var effects=state.terminal().orElseThrow().effects();
        emit("INVENTORY "+phase+" "+run+" "+state.trace()+" "+before+" "+after+" "+
            effects.confirmed()+" "+effects.receipts().size());
        run=null;
        before=-1;
        phase=phase.equals("prefilled") ? "empty" : "reconnect";
    }
}
