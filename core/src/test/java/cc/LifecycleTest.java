package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LifecycleTest {

    @Test void CT03(){
        var h=new ControlledHost();h.pause=true;
        try(var app=open(h,Mode.SIMULATION,1)){
            var f=app.submit(h.a,cmd("request work a")).toCompletableFuture();
            app.tick();assertFalse(f.isDone());assertTrue(h.messages.isEmpty());
            var a=h.ack;
            h.pending.complete(new Ack(a.run(),a.scope(),42,a.generation(),a.revision(),true));
            for(int i=0;i<102;i++)app.tick();
            assertInstanceOf(Rejected.class,f.join());
            assertTrue(h.messages.stream().noneMatch(m->m.contains("accepted run")));
        }
    }
    @Test void CT05(){
        for(int delay:List.of(1,20)){
            var h=new ControlledHost();
            try(var app=open(h,Mode.SIMULATION,delay)){
                var id=submit(app,h.a,"request work a");
                for(int i=0;i<delay*5-1;i++)app.tick();
                assertEquals("run unavailable",app.cancel(h.b,id).message());
                app.cancel(h.a,id);app.cancel(h.a,id);
                var terminal=finish(app,h.a,id);
                assertEquals(Shell.CANCELLED,terminal.terminal().get().shell());
                assertEquals(terminal,app.cancel(h.a,id));
                assertEquals(1,h.disk.size());
            }
        }
    }
}
