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
}
