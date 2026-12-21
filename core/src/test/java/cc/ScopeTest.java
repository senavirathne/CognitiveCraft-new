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
    @Test void CT04Recovery(){
        var h=new ControlledHost();
        UUID id;
        try(var app=open(h,Mode.SIMULATION,1)){
            id=submit(app,h.a,"request work x");
            finish(app,h.a,id);
        }
        try(var app=open(h,Mode.SIMULATION,1)){
            assertEquals(Phase.CLOSED,app.status(h.a,id).phase());
            assertFalse(app.suggest(h.b,false).contains(id));
            assertEquals("run unavailable",app.status(h.b,id).message());
            var foreign=new PrincipalSource(UUID.randomUUID(),h.a.principal(),1,Host.DRIVER);
            assertThrows(IllegalArgumentException.class,()->app.connect(foreign));
            assertEquals("run unavailable",app.status(foreign,id).message());
        }
        try(var app=open(h,Mode.PRODUCTION,1)){
            assertEquals("run unavailable",app.status(h.a,id).message());
            assertTrue(app.suggest(h.a,false).isEmpty());
        }
    }
}
