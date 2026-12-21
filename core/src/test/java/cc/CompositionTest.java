package cc;

import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import java.security.MessageDigest;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompositionTest {
    record Probe(String id,String op,List<String> owners){}
    static List<Probe> probes() throws Exception {
        byte[] bytes=Files.readAllBytes(Path.of("e2e/scenarios.json"));
        assertEquals("adc6fe33b11db6944aa379b0e23bc8e9d8da51de4277ee709fd8778416d4827e",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        var matcher=java.util.regex.Pattern.compile(
            "\"id\": \"([^\"]+)\",\\s+\"operation\": \"(\\w+)\",\\s+\"owners\": \\[([^]]+)\\]")
            .matcher(new String(bytes,java.nio.charset.StandardCharsets.UTF_8));
        List<Probe> rows=new ArrayList<>();
        while(matcher.find())rows.add(new Probe(matcher.group(1),matcher.group(2),
            Arrays.asList(matcher.group(3).replaceAll("[\\s\"]","").split(","))));
        assertEquals(54,rows.size());
        assertEquals(54,rows.stream().map(Probe::id).distinct().count());
        return rows;
    }
    static class Evidence {
        final Set<UUID> seen=new HashSet<>();
        void record(UUID run,UUID trace){
            if(run==null || trace==null || run.equals(trace) || seen.contains(run) || seen.contains(trace))
                throw new IllegalArgumentException("reused evidence");
            seen.add(run);seen.add(trace);
        }
    }
    static Stage stage(Component c,long sequence,UUID in,UUID out,boolean preview){
        return new Stage(c,Binding.SIMULATED,sequence,"ok",UUID.randomUUID(),in,out,1,sequence,preview);
    }
    @Test void CT10Faults(){
        var a=UUID.randomUUID();var b=UUID.randomUUID();var c=UUID.randomUUID();
        var first=stage(Component.Domain,1,a,b,false);
        var second=stage(Component.Knowledge,2,b,c,false);
        var expected=List.of("Domain","Knowledge");
        FullFakes.verify(expected,List.of(first,second),Binding.SIMULATED);
        for(var bad:List.of(List.of(first),List.of(first,stage(Component.Knowledge,2,a,c,false)),
                List.of(first,first),List.of(second,first),List.of(first,second,second),
                List.of(first,stage(Component.Knowledge,2,b,c,true)),
                List.of(first,stage(Component.Knowledge,2,b,b,false))))
            assertThrows(IllegalArgumentException.class,()->FullFakes.verify(expected,bad,Binding.SIMULATED));
        var evidence=new Evidence();
        evidence.record(a,b);
        assertThrows(IllegalArgumentException.class,()->evidence.record(a,c));
        assertThrows(IllegalArgumentException.class,()->evidence.record(c,b));
        assertThrows(IllegalArgumentException.class,()->evidence.record(c,a));
        assertThrows(IllegalArgumentException.class,()->evidence.record(b,c));
        assertThrows(IllegalArgumentException.class,()->evidence.record(c,c));
        evidence.record(c,UUID.randomUUID());
    }

    @Test void CT10PairedConsumer() throws Exception {
        var f=new FullFakes();
        var ports=f.ports();
        var domain=(cc.domain.Domain)ports.get(Component.Domain);
        var knowledge=(cc.knowledge.Knowledge)ports.get(Component.Knowledge);
        var id=UUID.randomUUID();
        var budget=new Budget(0,400,120);
        var scope=new Scope(id,id,id,Mode.SIMULATION);
        var start=new Context(scope,1,id,1,400,budget,1,id,1,false);
        var event=(Ready<Scoped>)domain.scope(start,(Intent)FullFakes.example(Component.Understanding,id));
        var next=new Context(scope,1,id,1,400,budget,2,event.stage().output(),2,false);
        var v=event.value();
        var copy=new Scoped(v.intent(),v.domain(),v.actor(),v.permitted(),v.revision(),v.simulated());
        knowledge.lookup(next,v);
        knowledge.lookup(next,copy);
        assertEquals(v,copy);
        FullFakes.checkPayload(v,f.consumed.get(1),false);
        assertThrows(IllegalArgumentException.class,()->FullFakes.checkPayload(v,f.consumed.get(2),false));
    }

    @Test void CT10FakeRoutes() throws Exception {
        Set<String> previews=new HashSet<>();
        Map<String,List<String>> routes=new TreeMap<>();
        for(var row:probes())routes.put(row.op(),row.owners());
        routes.put("plan",List.of("Domain","Knowledge","Resolver","Research","Coordination","Execution"));
        routes.put("catalog",List.of("Domain","Knowledge"));
        for(String op:routes.keySet()){
            var h=new ControlledHost();
            var f=new FullFakes();
            try(var app=driver(h,f)){
                var status=finish(app,h.a,submit(app,h.a,"request "+op+" opaque"));
                assertEquals(Shell.PREVIEW_COMPLETE,status.terminal().orElseThrow().shell());
                assertEquals(routes.get(op),f.calls.stream().map(Enum::name).toList());
                f.checkChain(status);
                for(int i=1;i<f.calls.size();i++)if(f.contexts.get(i).preview())
                    previews.add(f.calls.get(i-1)+"/"+f.calls.get(i));
            }
            for(int i=0;i<f.calls.size();i++){
                var stop=new FullFakes();stop.haltAt=f.calls.get(i);
                var x=new ControlledHost();
                try(var app=driver(x,stop)){
                    var status=finish(app,x.a,submit(app,x.a,"request "+op+" different"));
                    assertEquals(f.calls.subList(0,i+1),stop.calls);
                    assertEquals(Shell.FAILED,status.terminal().orElseThrow().shell());
                    stop.checkChain(status);
                }
            }
        }
        assertEquals(Set.of("Resolver/Research","Research/Execution","Research/Coordination",
            "Knowledge/Coordination"),previews);
    }

    @Test void CT10() throws Exception {
        var plan=probes();
        var evidence=new Evidence();
        for(var rows:List.of(plan,plan.reversed()))for(Mode mode:Mode.values()){
            var h=new ControlledHost();
            try(var app=open(h,mode,1)){
                boolean sim=mode==Mode.SIMULATION;
                for(var row:rows){
                    var id=submit(app,h.a,"request "+row.op()+" custom:abc");
                    var status=finish(app,h.a,id);
                    evidence.record(id,status.trace());
                    assertEquals(id,status.run());
                    var expected=sim?row.owners():row.owners().subList(0,1);
                    FullFakes.verify(expected,status.stages(),sim?Binding.SIMULATED:Binding.UNAVAILABLE);
                    assertEquals(status.trace(),status.stages().getFirst().predecessor());
                    var terminal=status.terminal().orElseThrow();
                    assertEquals(sim?Shell.PREVIEW_COMPLETE:Shell.UNAVAILABLE,terminal.shell());
                    assertTrue(status.message().contains(sim?"done (simulated)":"not available yet: "+expected.getFirst()));
                    assertEquals(FullFakes.NONE,terminal.effects());
                    assertEquals(Phase.CLOSED,status.phase());
                    assertEquals(status,h.disk.get(id).status());
                    assertEquals(h.a.principal()+" "+status.message(),h.messages.getLast());
                    for(var stage:status.stages()){
                        assertEquals(stage.sequence()+1,stage.ticks());
                        assertEquals(sim?"preview":"unsupported",stage.code());
                        assertTrue(status.message().contains(stage.owner()+"["+stage.binding()+"]"));
                    }
                }
                for(String text:List.of("ask abc","ask こんにちは")){
                    var s=finish(app,h.a,submit(app,h.a,text));
                    assertEquals(List.of(Component.Understanding),s.stages().stream().map(Stage::owner).toList());
                }
            }
        }
        assertEquals(432,evidence.seen.size());
    }
}
