package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OutcomesTest {
    @Test void CT07() throws Exception {
        assertEquals(7,Route.values().length);
        for(Outcome[] group:List.<Outcome[]>of(Route.values(),End.values(),ResearchEnd.values())){
            for(Outcome outcome:group){
                var h=new ControlledHost();
                var f=new FullFakes();
                f.haltAt=outcome instanceof Route ? Component.Resolver :
                         outcome instanceof End ? Component.Execution : Component.Research;
                var effects=outcome instanceof End
                    ? new Effects(Certainty.PARTIAL,1,2,List.of(UUID.randomUUID())) : FullFakes.NONE;
                var reason=outcome==Route.UNAUTHORIZED?Reason.AUTHORITY_DENIED:
                    outcome==Route.BLOCKED?Reason.RESOURCE_MISSING:
                    outcome==Route.INCOMPATIBLE?Reason.DEPENDENCY_INCOMPATIBLE:Reason.ACTION_FAILED;
                f.failure=new Failure(outcome,reason,effects);
                try(var app=driver(h,f)){
                    var status=finish(app,h.a,submit(app,h.a,"request strategy key"));
                    var terminal=status.terminal().orElseThrow();
                    assertEquals(Shell.FAILED,terminal.shell());
                    assertEquals(outcome,terminal.last().orElseThrow());
                    assertEquals(f.haltAt,terminal.owner().orElseThrow());
                    assertEquals(reason,terminal.reason());
                    assertEquals(effects,terminal.effects());
                    assertEquals(f.haltAt,f.calls.getLast());
                    assertEquals(1,Collections.frequency(f.calls,f.haltAt));
                    f.checkChain(status);
                }
            }
        }
        var h=new ControlledHost();
        try(var app=open(h,Mode.SIMULATION,1)){
            for(String cmd:List.of("citizens","ask anything"))
                assertTrue(finish(app,h.a,submit(app,h.a,cmd)).terminal().orElseThrow().last().isEmpty());
        }
    }
    @Test void CT07Blockers() throws Exception {
        for(var reason:List.of(Reason.ARTIFACT_QUARANTINED,Reason.STALE_OBSERVATION,
                Reason.FACILITY_MISSING,Reason.AUTHORITY_DENIED)){
            var h=new ControlledHost();var f=new FullFakes();
            f.haltAt=Component.Resolver;
            f.failure=new Failure(Route.BLOCKED,reason,FullFakes.NONE);
            try(var app=driver(h,f)){
                var result=finish(app,h.a,submit(app,h.a,"request teach key"));
                assertEquals(List.of(Component.Domain,Component.Knowledge,Component.Resolver),f.calls);
                assertEquals(reason,result.terminal().orElseThrow().reason());
                assertEquals(Route.BLOCKED,result.terminal().orElseThrow().last().orElseThrow());
            }
        }
    }
}
