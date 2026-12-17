package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OutcomesTest {

    @Test void CT07(){
        assertEquals(7,Route.values().length);
        for(Outcome[] group:List.<Outcome[]>of(Route.values(),End.values(),ResearchEnd.values()))
            for(Outcome result:group){
                var halt=(Halt<?>)FullFakes.halt(result,null);
                assertSame(result,halt.failure().outcome());
                assertEquals(1,halt.failure().effects().remaining());
            }
        var h=new ControlledHost();
        try(var app=open(h,Mode.SIMULATION,1)){
            var s=finish(app,h.a,submit(app,h.a,"citizens"));
            assertTrue(s.terminal().get().last().isEmpty());
        }
    }
}
