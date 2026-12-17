package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ScopeTest {

    @Test void CT04(){
        var h=new ControlledHost();
        try(var app=open(h,Mode.SIMULATION,1)){
            var id=submit(app,h.a,"request work x");
            assertEquals(app.status(h.b,UUID.randomUUID()).message(),app.status(h.b,id).message());
            assertFalse(app.suggest(h.b,false).contains(id));
            assertTrue(app.suggest(h.a,true).contains(id));
            var other=submit(app,h.b,"request work x");
            app.disconnect(h.a);
            var next=new PrincipalSource(h.world,h.a.principal(),2,Host.DRIVER);
            app.connect(next);
            h.messages.clear();
            assertEquals(Phase.CLOSED,finish(app,next,id).phase());
            assertEquals(Phase.CLOSED,finish(app,h.b,other).phase());
            assertTrue(h.messages.stream().noneMatch(m->m.contains(id.toString())));
            assertEquals("run unavailable",app.status(h.a,id).message());
            assertFalse(app.suggest(next,true).contains(id));
        }
    }
}
