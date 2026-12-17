package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompositionTest {

    @Test void CT10Faults(){
        var first=new Stage(Component.Domain,Binding.SIMULATED,1,"ok",UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),1,1,false);
        var wrong=new Stage(Component.Knowledge,Binding.SIMULATED,2,"ok",UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),1,1,false);
        var expected=List.of("Domain","Knowledge");
        for(var bad:List.of(List.of(first),List.of(first,wrong),List.of(first,first),List.of(wrong,first)))
            assertThrows(IllegalArgumentException.class,()->FullFakes.verify(expected,bad,Binding.SIMULATED));
    }
    @Test void CT10() throws Exception {
        String json=Files.readString(Path.of("e2e/scenarios.json"));
        var matcher=java.util.regex.Pattern.compile("\"operation\": \"(\\w+)\",\\s+\"owners\": \\[([^]]+)\\]").matcher(json);
        int count=0;
        while(matcher.find()){
            String op=matcher.group(1);
            var expected=Arrays.asList(matcher.group(2).replaceAll("[\\s\"]","").split(","));
            for(Mode mode:Mode.values()){
                var h=new ControlledHost();
                try(var app=open(h,mode,1)){
                    boolean sim=mode==Mode.SIMULATION;
                    var status=finish(app,h.a,submit(app,h.a,"request "+op+" custom:abc"));
                    FullFakes.verify(sim?expected:expected.subList(0,1),status.stages(),sim?Binding.SIMULATED:Binding.UNAVAILABLE);
                    assertEquals(sim?Shell.PREVIEW_COMPLETE:Shell.UNAVAILABLE,status.terminal().get().shell());
                    assertTrue(status.message().contains(sim?"done (simulated)":"not available yet: "+expected.getFirst()));
                    assertEquals(0,status.terminal().get().effects().confirmed());
                    count++;
                }
            }
        }
        assertEquals(108,count);
    }
}
