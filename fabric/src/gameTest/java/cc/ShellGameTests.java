package cc;
import cc.contract.Outcomes.Shell;
import cc.contract.Types.*;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
public final class ShellGameTests implements DedicatedServerModInitializer {
    @GameTest
    public void registered(GameTestHelper h) {
        var node=h.getLevel().getServer().getCommands().getDispatcher().getRoot().getChild("cc");
        h.assertTrue(node!=null && !node.getChildren().isEmpty(),"absent player channel");
        h.succeed();
    }
    // CC-4 in the running server: a SERVER host refuses test and in-process adapters, in both modes, before it uses any.
    @GameTest
    public void refused(GameTestHelper h) {
        var calls=Collections.synchronizedList(new ArrayList<String>());
        var bound=new ArrayList<String>();
        try{
            var composition=Class.forName("cc.Composition");
            Class<?> host=Class.forName("cc.contract.Types$Host"),mode=Class.forName("cc.contract.Types$Mode"),
                player=Class.forName("cc.contract.Ports$Player"),storage=Class.forName("cc.contract.Ports$Storage"),
                clock=Class.forName("cc.contract.Ports$Clock");
            var bind=composition.getMethod("bind",UUID.class,host,mode,int.class,player,storage);
            var serve=composition.getMethod("bind",UUID.class,host,mode,int.class,player,storage,clock);
            Object server=host.getField("SERVER").get(null),testPlayer=fake(player,calls),testStorage=fake(storage,calls),
                testClock=fake(clock,calls),driver=Class.forName("cc.adapter.Driver").getConstructor(BiConsumer.class)
                    .newInstance((BiConsumer<Object,Object>)(recipient,message)->calls.add("Driver.reply"));
            try(var disk=(AutoCloseable)composition.getMethod("files",Path.class).invoke(null,Files.createTempDirectory("cc"))){
                for(Object m:mode.getEnumConstants())
                    for(Object[] adapters:List.of(new Object[]{testPlayer,testStorage},new Object[]{testPlayer,disk},
                            new Object[]{driver,testStorage},new Object[]{driver,disk},
                            new Object[]{testPlayer,disk,testClock},new Object[]{driver,disk,testClock})){
                        var args=new ArrayList<Object>(List.of(UUID.randomUUID(),server,m,1));
                        args.addAll(Arrays.asList(adapters));
                        var set=m+" "+Arrays.toString(adapters);
                        try(var app=(AutoCloseable)(adapters.length==2?bind:serve).invoke(null,args.toArray())){
                            bound.add(set);
                        }catch(InvocationTargetException e){
                            if(!(e.getCause() instanceof IllegalArgumentException))bound.add(set+" "+e.getCause());
                        }
                    }
            }
        }catch(Exception e){
            h.fail("refusal check failed: "+e);
        }
        h.assertTrue(bound.isEmpty(),"server host bound "+bound);
        h.assertTrue(calls.isEmpty(),"adapter called "+calls);
        h.succeed();
    }
    private static final int WARMUP=200, MEASURED=400;

    // Read the live binding and its clock without replacing any part of the server callback.
    private static VarHandle field(Class<?> type,String name,Class<?> value){
        try{
            return MethodHandles.privateLookupIn(type,MethodHandles.lookup()).findVarHandle(type,name,value);
        }catch(ReflectiveOperationException e){
            throw new IllegalStateException("missing server binding");
        }
    }

    @Override
    public void onInitializeServer(){
        var output=System.getProperty("cc.samples");
        if(output!=null)ServerLifecycleEvents.SERVER_STARTED.register(server->timing(server,Path.of(output)));
    }

    private static void save(Path output,long[] samples){
        var temp=output.resolveSibling(output.getFileName()+".tmp");
        var lines=new StringBuilder();
        for(long ns:samples)lines.append(ns).append('\n');
        try{
            Files.writeString(temp,lines,StandardOpenOption.CREATE_NEW);
            Files.move(temp,output,StandardCopyOption.ATOMIC_MOVE);
        }catch(IOException e){
            throw new IllegalStateException("sample output failed");
        }
    }

    private static void timing(MinecraftServer server,Path output){
        if(!(server instanceof DedicatedServer))throw new IllegalStateException("dedicated server required");
        int boot=server.getTickCount();
        var mod=FabricLoader.getInstance().getEntrypoints("server",DedicatedServerModInitializer.class).stream()
            .filter(Initializer.class::isInstance).map(Initializer.class::cast).findFirst().orElseThrow();
        var channel=field(Initializer.class,"channel",FabricPlayer.class);
        var world=field(FabricPlayer.class,"world",UUID.class);
        var tick=field(Root.class,"tick",long.class);
        var mode=Mode.valueOf(System.getProperty("cc.mode").toUpperCase(Locale.ROOT));
        var expected=mode==Mode.SIMULATION?Shell.PREVIEW_COMPLETE:Shell.UNAVAILABLE;

        class Probe {
            final long[] samples=new long[WARMUP+MEASURED];
            int count,serverTick,submitted;
            long start,shellTick;
            boolean submittedAfterWarmup,measuredWork;
            App app;
            PrincipalSource source;
            CompletableFuture<Submission> pending;
            CompletableFuture<Void> writing;

            // Bracket Fabric's default phase, including the mod's tick and telemetry flush.
            void before(MinecraftServer current){
                if(writing!=null){
                    if(writing.isCompletedExceptionally())throw new IllegalStateException("sample output failed");
                    return;
                }
                var rate=current.tickRateManager();
                if(current!=server || rate.tickrate()!=20 || rate.isFrozen() || rate.isSprinting()
                        || count>0 && current.getTickCount()!=serverTick+1)
                    throw new IllegalStateException("invalid server cadence");
                serverTick=current.getTickCount();
                if(app==null){
                    var bound=(FabricPlayer)channel.get(mod);
                    if(serverTick-boot>400)throw new IllegalStateException("server shell not ready");
                    if(bound==null || !bound.app.ready())return;
                    app=bound.app;
                    source=new PrincipalSource((UUID)world.get(bound),UUID.randomUUID(),1,Host.SERVER);
                    app.connect(source);
                }
                work();
                if(count==samples.length)return;
                shellTick=(long)tick.get(app);
                start=System.nanoTime();
            }
            void after(MinecraftServer current){
                long elapsed=System.nanoTime()-start;
                if(app==null || count==samples.length)return;
                if(current!=server || current.getTickCount()!=serverTick || elapsed<=0
                        || (long)tick.get(app)!=shellTick+1 || !app.ready())
                    throw new IllegalStateException("missing or invalid server tick");
                samples[count++]=elapsed;
            }
            // Keep one request in flight, then drain it after the final timed callback.
            void work(){
                if(pending!=null){
                    if(serverTick-submitted>400)throw new IllegalStateException("native request deadline");
                    if(!pending.isDone())return;
                    if(!(pending.resultNow() instanceof Accepted accepted))
                        throw new IllegalStateException("native request rejected");
                    var status=app.status(source,accepted.run());
                    if(status.phase()==Phase.FENCED)throw new IllegalStateException("native request fenced");
                    if(status.phase()!=Phase.CLOSED)return;
                    if(status.terminal().orElseThrow().shell()!=expected
                            || status.stages().size()!=(mode==Mode.SIMULATION?7:1))
                        throw new IllegalStateException("unexpected native outcome");
                    if(submittedAfterWarmup && count<samples.length)measuredWork=true;
                }
                if(count<samples.length){
                    submitted=serverTick;
                    submittedAfterWarmup=count>=WARMUP;
                    pending=app.submit(source,new Envelope(Form.COMMAND,"request strategy example:probe")).toCompletableFuture();
                    return;
                }
                app.disconnect(source);
                if(!measuredWork)throw new IllegalStateException("no completed work during measurement");
                writing=CompletableFuture.runAsync(()->save(output,samples));
            }
        }
        var probe=new Probe();
        var event=ServerTickEvents.END_SERVER_TICK;
        var before=Identifier.parse("cc_tests:before");
        var after=Identifier.parse("cc_tests:after");
        event.addPhaseOrdering(before,Event.DEFAULT_PHASE);
        event.addPhaseOrdering(Event.DEFAULT_PHASE,after);
        event.register(before,probe::before);
        event.register(after,probe::after);
    }
    // A recording port: zero values, so a composition that uses it before refusing shows each call.
    private static Object fake(Class<?> port,List<String> calls){
        return Proxy.newProxyInstance(port.getClassLoader(),new Class<?>[]{port},(proxy,method,args)->{
            if(method.getDeclaringClass()==Object.class)return switch(method.getName()){
                case "equals"->proxy==args[0];
                case "hashCode"->System.identityHashCode(proxy);
                default->"test "+port.getSimpleName();
            };
            calls.add(port.getSimpleName()+"."+method.getName());
            if(method.getReturnType()==boolean.class)return false;
            if(method.getReturnType()==long.class)return 0L;
            return null;
        });
    }
}
