package cc;

import cc.contract.Types.*;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.world.level.storage.LevelResource;
import java.util.*;
import java.util.concurrent.TimeUnit;

public final class Initializer implements DedicatedServerModInitializer {
    private FabricPlayer channel;
    public void onInitializeServer(){
        var mode=Mode.valueOf(System.getProperty("cc.mode","production").toUpperCase(Locale.ROOT));
        int ticks=Integer.parseInt(System.getProperty("cc.ticks","1"));
        if(ticks<1||ticks>20)throw new IllegalArgumentException("invalid stage interval");
        ServerLifecycleEvents.SERVER_STARTING.register(server->{
            var path=server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            var store=Composition.files(path.resolve("cognitivecraft").resolve(mode.name().toLowerCase(Locale.ROOT)));
            UUID world;
            try{world=store.world().toCompletableFuture().get(30,TimeUnit.SECONDS);}
            catch(Exception e){
                store.close();
                throw new IllegalStateException("world identity unavailable",e);
            }
            channel=new FabricPlayer(world);
            channel.app=Composition.bind(world,Host.SERVER,mode,ticks,channel,store,new ServerClock(server));
        });
        ServerPlayConnectionEvents.JOIN.register((handler,sender,server)->channel.join(handler));
        ServerPlayConnectionEvents.DISCONNECT.register((handler,server)->channel.leave(handler));
        ServerTickEvents.END_SERVER_TICK.register(server->channel.app.tick());
        ServerLifecycleEvents.SERVER_STOPPED.register(server->{if(channel!=null)channel.app.close();});
        CommandRegistrationCallback.EVENT.register((dispatcher,access,environment)->
            dispatcher.register(Commands.literal("cc").then(Commands.argument("request",StringArgumentType.greedyString())
                .suggests((context,builder)->{
                    var source=channel.who(context.getSource().getPlayer());
                    String input=builder.getRemaining();
                    if(input.startsWith("status ")||input.startsWith("cancel ")){
                        var target=builder.createOffset(builder.getStart()+7);
                        for(var id:channel.suggest(source,input.startsWith("cancel ")))
                            if(id.toString().startsWith(target.getRemaining()))target.suggest(id.toString());
                        return target.buildFuture();
                    }
                    return builder.buildFuture();
                }).executes(context->{
                    var player=context.getSource().getPlayerOrException();
                    String request=StringArgumentType.getString(context,"request");
                    return channel.receive(channel.who(player),new Envelope(Form.COMMAND,request))?1:0;
                }))));
        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message,sender,params)->{
            String raw=message.signedContent();
            if(!raw.startsWith("@cc "))return true;
            channel.receive(channel.who(sender),new Envelope(Form.CHAT,raw));
            return false;
        });
    }
}
