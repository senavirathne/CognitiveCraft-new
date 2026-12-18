package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BindingsTest {

    @Test void CT08() throws Exception {
        var m=type().getMethod("validate",Mode.class,List.class);
        var entries=new ArrayList<String>();
        for(var c:Component.values())entries.add(c+":UNAVAILABLE");
        m.invoke(null,Mode.PRODUCTION,entries);
        for(String bad:List.of("Domain:SIMULATED","Domain:REAL","Test:UNAVAILABLE","Domain:UNAVAILABLE:SIMULATED")){
            var copy=new ArrayList<>(entries);copy.set(0,bad);
            assertThrows(java.lang.reflect.InvocationTargetException.class,()->m.invoke(null,Mode.PRODUCTION,copy));
        }
        assertThrows(java.lang.reflect.InvocationTargetException.class,()->m.invoke(null,Mode.PRODUCTION,List.of()));
    }
    @Test void CT09() throws Exception {
        type();
        for(Component c:Component.values())for(String kind:List.of("Simulated","Unavailable")){
            String pkg="cc."+c.name().toLowerCase()+".";
            var impl=Class.forName(pkg+kind);
            assertTrue(Class.forName(pkg+c).isAssignableFrom(impl));
            assertNotNull(impl.getConstructor().newInstance());
        }
    }
    @Test void CT08Graph() throws Exception {
        var requireReal=type().getMethod("requireReal",Value.class);
        var id=UUID.randomUUID();
        var scope=new Scoped((Intent)FullFakes.example(Component.Understanding,id),id,id,false,1,false);
        var hidden=new Inventory(scope,true,"",List.of(),true,true,false);
        var ex=assertThrows(java.lang.reflect.InvocationTargetException.class,()->requireReal.invoke(null,hidden));
        assertInstanceOf(IllegalArgumentException.class,ex.getCause());
        requireReal.invoke(null,new Intent(Form.COMMAND,"work","key",Map.of(),false));
        var h=new ControlledHost();
        var driver=type().getMethod("bindDriver",UUID.class,Mode.class,int.class,
            cc.contract.Ports.Player.class,cc.contract.Ports.Storage.class,Map.class);
        var ports=new FullFakes().ports();
        assertThrows(java.lang.reflect.InvocationTargetException.class,()->
            driver.invoke(null,h.world,Mode.PRODUCTION,1,h,h,ports));
        ports.remove(Component.Execution);
        assertThrows(java.lang.reflect.InvocationTargetException.class,()->
            driver.invoke(null,h.world,Mode.SIMULATION,1,h,h,ports));
        for(Mode mode:Mode.values()){
            var entries=new ArrayList<String>();
            for(var c:Component.values())entries.add(c+(mode==Mode.PRODUCTION?":UNAVAILABLE":":SIMULATED"));
            var m=type().getMethod("validate",Mode.class,List.class);
            m.invoke(null,mode,entries);
            entries.set(1,entries.getFirst());
            assertThrows(java.lang.reflect.InvocationTargetException.class,()->m.invoke(null,mode,entries));
            var factory=type().getMethod("bind",UUID.class,Host.class,Mode.class,int.class,
                cc.contract.Ports.Player.class,cc.contract.Ports.Storage.class);
            try(var server=(App)factory.invoke(null,h.world,Host.SERVER,mode,1,h,h)){
                server.tick();
                assertThrows(IllegalArgumentException.class,()->server.connect(h.a));
                var player=new PrincipalSource(h.world,h.a.principal(),1,Host.SERVER);
                server.connect(player);
                var status=finish(server,player,submit(server,player,"request strategy key"));
                assertEquals(mode==Mode.SIMULATION?7:1,status.stages().size());
            }
        }
    }
    @Test void CT09Operations() throws Exception {
        type();
        Set<UUID> links=new HashSet<>();
        for(Component owner:Component.values())for(String kind:List.of("Simulated","Unavailable")){
            Class<?> port=FullFakes.port(owner);
            Object impl=Class.forName(port.getPackageName()+"."+kind).getConstructor().newInstance();
            if(impl instanceof cc.contract.Continuation<?> continuation){
                var id=UUID.randomUUID();
                var ctx=new Context(new Scope(id,id,id,Mode.SIMULATION),1,id,1,400,new Budget(0,400,120),1,id,1,false);
                var unknown=new Handle<>(owner,1,99);
                var cleanup=new CleanupToken(id,2,20);
                assertThrows(IllegalStateException.class,()->continuation.pollWork(ctx,unknown));
                assertThrows(IllegalStateException.class,()->continuation.stop(cleanup,unknown));
                assertThrows(IllegalStateException.class,()->continuation.pollCleanup(cleanup,unknown));
            }
            for(var method:port.getDeclaredMethods()){
                Object first=null;
                for(int i=1;i<=2;i++){
                    var id=UUID.randomUUID();
                    var s=new Scope(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),kind.equals("Simulated")?Mode.SIMULATION:Mode.PRODUCTION);
                    var c=new Context(s,i,UUID.randomUUID(),i,400,new Budget(0,400,120),i,id,2,false);
                    Object input=switch(method.getName()){
                        case "interpret" -> new Envelope(Form.CHAT,"@cc /op "+id);
                        case "scope" -> new Intent(Form.COMMAND,"work",id.toString(),Map.of(),false);
                        case "lookup" -> FullFakes.example(Component.Domain,id);
                        case "publish" -> FullFakes.example(Component.Research,id);
                        case "resolve" -> FullFakes.example(Component.Knowledge,id);
                        case "evaluate","assign" -> FullFakes.example(Component.Resolver,id);
                        case "execute" -> FullFakes.example(Component.Coordination,id);
                        default -> throw new AssertionError(method);
                    };
                    var step=(Step<?>)method.invoke(impl,c,input);
                    var stage=step.stage();
                    assertEquals(owner,stage.owner());
                    assertEquals(i,stage.sequence());
                    assertEquals(id,stage.predecessor());
                    assertNotNull(stage.output());
                    assertTrue(links.add(stage.output()));
                    if(kind.equals("Unavailable")){
                        var failure=assertInstanceOf(Halt.class,step).failure();
                        assertEquals(Binding.UNAVAILABLE,stage.binding());
                        assertEquals(Reason.UNSUPPORTED_RUNTIME,failure.reason());
                        assertEquals(FullFakes.NONE,failure.effects());
                    }else{
                        assertEquals(Binding.SIMULATED,stage.binding());
                        var value=assertInstanceOf(Value.class,assertInstanceOf(Ready.class,step).value());
                        assertTrue(value.simulated());
                        if(value instanceof Scoped v)assertFalse(v.permitted());
                        if(value instanceof Progress v)assertEquals(FullFakes.NONE,v.effects());
                        if(value instanceof Assessment v)assertFalse(v.recommend());
                        if(first==null)first=value;else assertEquals(first,value);
                    }
                }
            }
        }
    }
}
