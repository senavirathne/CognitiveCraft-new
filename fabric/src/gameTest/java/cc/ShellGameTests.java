package cc;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
public final class ShellGameTests {
    @GameTest
    public void registered(GameTestHelper h) {
        var node=h.getLevel().getServer().getCommands().getDispatcher().getRoot().getChild("cc");
        h.assertTrue(node!=null && !node.getChildren().isEmpty(),"absent player channel");
        h.succeed();
    }
    // CC-4 in the running server: a SERVER host refuses test and in-process adapters, in both modes, before it uses any.
    // The product classes are not on this file's compile path, so it reaches the entries the contracts fix by reflection.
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
