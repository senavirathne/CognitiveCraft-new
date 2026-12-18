package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class IngressTest {

    @Test void CT01(){
        var h=new ControlledHost();
        try(var app=open(h,Mode.SIMULATION,1)){
            for(String v:List.of("hello","foo @cc x","@ccc x"," @cc x","@ccx"))
                assertFalse(app.receive(h.a,new Envelope(Form.CHAT,v)));
            assertTrue(app.receive(h.a,new Envelope(Form.CHAT,"@cc ")));
            assertTrue(app.receive(h.a,new Envelope(Form.CHAT,"@cc "+"x".repeat(513))));
            assertTrue(h.disk.isEmpty());
            assertTrue(app.receive(h.a,new Envelope(Form.CHAT,"@cc try")));
            for(int i=0;i<10;i++)app.tick();
            assertEquals(1,h.disk.size());
            assertEquals(Component.Understanding,h.disk.values().iterator().next().status().stages().getFirst().owner());
            assertTrue(h.messages.stream().allMatch(m->m.startsWith(h.a.principal().toString())));
        }
    }
    @Test void CT02(){
        var h=new ControlledHost();
        try(var app=open(h,Mode.SIMULATION,1)){
            for(String s:List.of("request other x","request work x a=1 a=2","request work x owner=x",
                    "request work x domain=x","request work x principal=x","request work X","request work "+"x".repeat(97),
                    "request work x a="+"x".repeat(129),"ask "+"ø".repeat(257),"ask    ","ask "+(char)0xd800,
                    "enroll invalid","name "+UUID.randomUUID()+" unquoted","request work x extra"))
                assertInstanceOf(Rejected.class,app.submit(h.a,cmd(s)).toCompletableFuture().join(),s);
            for(String s:List.of("request work "+"x".repeat(96)+" a="+"v".repeat(128),"ask "+"ø".repeat(256),
                    "inference","citizens","enroll "+UUID.randomUUID(),"name "+UUID.randomUUID()+" \"A B\"",
                    "catalog","request plan arbitrary:test","request catalog z"))
                assertEquals(Shell.PREVIEW_COMPLETE,finish(app,h.a,submit(app,h.a,s)).terminal().get().shell());
        }
    }
    @Test void CT02Bounds(){
        var h=new ControlledHost();
        try(var app=open(h,Mode.SIMULATION,1)){
            for(int delta:List.of(-1,0,1)){
                String prefix="request work key";
                String args=java.util.stream.IntStream.range(0,16+delta)
                    .mapToObj(i->" a"+i+"=v").collect(java.util.stream.Collectors.joining());
                var exact=new StringBuilder(prefix);
                for(int i=0;i<15;i++)exact.append(" a"+i+"="+"x".repeat(128));
                exact.append(" b=");
                exact.append("y".repeat(2048+delta-exact.length()));
                for(String value:List.of("ask "+"x".repeat(512+delta),"request plan "+"k".repeat(96+delta),
                        prefix+" "+"a".repeat(32+delta)+"=v",prefix+" a="+"x".repeat(128+delta),
                        "name "+UUID.randomUUID()+" \""+"a".repeat(48+delta)+"\"",prefix+args,exact.toString())){
                    if(delta>0)assertInstanceOf(Rejected.class,app.submit(h.a,cmd(value)).toCompletableFuture().getNow(null));
                    else assertEquals(Phase.CLOSED,finish(app,h.a,submit(app,h.a,value)).phase());
                }
            }
            int before=h.disk.size();
            for(String v:List.of("status garbage","cancel 0-0-0-0-0","status "+UUID.randomUUID()))
                assertTrue(app.receive(h.a,cmd(v)));
            assertEquals(before,h.disk.size());
            for(String ordinary:List.of("\"@cc ask\"","hey @cc ","@CC foo","@cc")){
                assertFalse(app.receive(h.b,new Envelope(Form.CHAT,ordinary)));
            }
            for(var p:List.of(h.a,h.b))assertTrue(app.receive(p,new Envelope(Form.CHAT,"@cc words")));
            for(int n=0;n<6;n++)app.tick();
            assertEquals(before+2,h.disk.size());
        }
    }
}
