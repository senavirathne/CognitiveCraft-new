package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LimitsTest {

    @Test void CT16(){
        type();
        var h=new ControlledHost();
        assertThrows(IllegalArgumentException.class,()->open(h,Mode.SIMULATION,21));
        try(var app=open(h,Mode.SIMULATION,20)){
            for(int i=0;i<32;i++){
                var source=h.person();app.connect(source);
                var f=app.submit(source,cmd("request strategy key"));
                assertFalse(f.toCompletableFuture().isDone());
                assertInstanceOf(Rejected.class,app.submit(source,cmd("ask x")).toCompletableFuture().join());
            }
            assertInstanceOf(Rejected.class,app.submit(h.a,cmd("ask y")).toCompletableFuture().join());
        }
    }
    @Test void CT16FairProgress() throws Exception {
        var f=new FullFakes();f.waitAt=Component.Domain;
        var h=new ControlledHost();
        try(var app=driver(h,f)){
            var stalled=submit(app,h.a,"request work key");
            for(int n=0;n<20;n++){
                var rejected=app.submit(h.a,cmd("ask x")).toCompletableFuture().getNow(null);
                assertInstanceOf(Rejected.class,rejected);
            }
            var other=submit(app,h.b,"ask available");
            assertEquals(Phase.CLOSED,finish(app,h.b,other).phase());
            long left=app.status(h.a,stalled).remaining();
            assertTrue(left<400);
            for(int i=0;i<400;i++)app.tick();
            var status=app.status(h.a,stalled);
            assertTrue(status.phase()==Phase.FENCED||status.phase()==Phase.CLOSED);
            assertFalse(status.message().contains("done (simulated)"));
            assertTrue(f.polls>0 && f.polls<=280);
        }
    }
}
