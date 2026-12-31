package cc;

import cc.adapter.FileStore;
import cc.contract.Types.*;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.*;
import java.util.concurrent.*;

public final class Initializer implements DedicatedServerModInitializer {
    private static final Logger LOG=LoggerFactory.getLogger(Initializer.class);
    // The reply while the shell is unbound: the one a bound shell gives before storage is ready.
    private static final String UNBOUND="request rejected: STORAGE_UNAVAILABLE";
    private Mode mode;
    private cc.research.providers.LocalModel model;
    private int ticks;
    private FileStore store;
    // The shell binds once the world identity is read. A failed read is retried every 100 ticks, one at a time.
    private CompletableFuture<UUID> identity;
    private int idle;
    private boolean warned;
    private FabricPlayer channel,retiring;
    public void onInitializeServer(){
        mode=Mode.valueOf(System.getProperty("cc.mode","production").toUpperCase(Locale.ROOT));
        ticks=Integer.parseInt(System.getProperty("cc.ticks","1"));
        if(ticks<1||ticks>20)throw new IllegalArgumentException("invalid stage interval");
        ServerLifecycleEvents.SERVER_STARTING.register(server->{
            var path=server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            store=FileStore.server(path,mode,System.getProperty("cc.telemetry"));
            model = mode == Mode.PRODUCTION ? cc.research.providers.LocalModel.configured(
                System.getenv("COGNITIVECRAFT_OLLAMA_MODEL"), FabricModelTransport::new).orElse(null) : null;
            identity=read();
            try{identity.get(5,TimeUnit.SECONDS);}
            catch(InterruptedException e){Thread.currentThread().interrupt();}
            catch(ExecutionException|TimeoutException slowOrFailed){}
            bind(server);
        });
        ServerPlayConnectionEvents.JOIN.register((handler,sender,server)->{if(channel!=null)channel.join(handler);});
        // Disconnect can arrive on Netty. A stopped server may execute tasks inline.
        ServerPlayConnectionEvents.DISCONNECT.register((handler,server)->server.execute(()->{
            if(server.isSameThread()&&channel!=null)channel.leave(handler);
        }));
        ServerTickEvents.END_SERVER_TICK.register(server->{
            if(channel!=null){
                channel.app.tick();
                store.flushTelemetry();
            }else if(identity!=null)bind(server);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server->{
            // Retire ingress and late binding before world saving. The worker
            // drains accepted jobs in order without blocking the server here.
            identity=null;
            if(channel!=null){
                retiring=channel;
                channel=null;
            }
            if(store!=null)store.beginClose();
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server->{
            // Keep the bounded completion check, including partial startup.
            var closing=retiring!=null?retiring:channel;
            channel=retiring=null;
            identity=null;
            if(closing!=null)closing.app.close();
            else if(store!=null)store.close();
        });
        CommandRegistrationCallback.EVENT.register((dispatcher,access,environment)->
            dispatcher.register(Commands.literal("cc").then(Commands.argument("request",StringArgumentType.greedyString())
                .suggests((context,builder)->{
                    if(channel==null)return builder.buildFuture();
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
                    if(channel==null){player.sendSystemMessage(Component.literal(UNBOUND));return 0;}
                    String request=StringArgumentType.getString(context,"request");
                    return channel.receive(channel.who(player),new Envelope(Form.COMMAND,request))?1:0;
                }))));
        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message,sender,params)->{
            String raw=message.signedContent();
            if(!raw.startsWith("@cc "))return true;
            if(channel==null)sender.sendSystemMessage(Component.literal(UNBOUND));
            else channel.receive(channel.who(sender),new Envelope(Form.CHAT,raw));
            return false;
        });
    }
    private CompletableFuture<UUID> read(){
        try{return store.world().toCompletableFuture();}
        catch(RuntimeException e){return CompletableFuture.failedFuture(e);}
    }
    private void bind(MinecraftServer server){
        if(identity.isCompletedExceptionally() && identity.exceptionNow() instanceof IllegalArgumentException invalid){
            store.beginClose();
            throw invalid;
        }
        if(identity.isDone()&&!identity.isCompletedExceptionally()){
            var world=identity.join();
            // Until binding succeeds, shutdown must close the store directly.
            var playerChannel=new FabricPlayer(world);
            var clock = new ServerClock(server);
            playerChannel.app = model == null ? Composition.bind(world, Host.SERVER, mode, ticks, playerChannel, store, clock)
                : Composition.bindLearningServer(world, mode, ticks, playerChannel, store, clock, model);
            channel=playerChannel;
            // Players who joined while the shell was unbound. Before the server starts there is no player list.
            var players=server.getPlayerList();
            if(players!=null)for(var player:players.getPlayers())channel.join(player.connection);
            if(warned)LOG.info("World identity read: requests are accepted");
            return;
        }
        if(!warned){
            warned=true;
            LOG.warn("World identity unavailable: requests are rejected until it is read",
                identity.isDone()?identity.exceptionNow():null);
        }
        if(identity.isDone()&&++idle>=100){idle=0;identity=read();}
    }
}
