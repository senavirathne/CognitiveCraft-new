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
    @Test void CT03PublicationCuts(){
        for(String fault:List.of("wrong sequence","wrong revision","late","refusal","success")){
            var h=new ControlledHost();h.pause=true;h.fail=fault.equals("refusal");
            try(var app=open(h,Mode.SIMULATION,1)){
                var result=app.submit(h.a,cmd("request work x")).toCompletableFuture();
                var a=h.ack;
                var pending=h.pending;
                app.tick();
                assertFalse(result.isDone());
                assertTrue(h.messages.isEmpty());
                if(fault.equals("late"))for(int i=0;i<101;i++)app.tick();
                pending.complete(new Ack(a.run(),a.scope(),a.epoch(),a.generation(),a.revision(),
                    fault.equals("wrong revision")?99:a.expectedRevision(),
                    fault.equals("wrong sequence")?99:a.sequence(),a.state()));
                h.pause=false;
                app.tick();
                if(fault.equals("success")){
                    assertInstanceOf(Accepted.class,result.getNow(null));
                    assertTrue(app.status(h.a,a.run()).stages().isEmpty());
                    app.tick();
                    assertEquals(1,app.status(h.a,a.run()).stages().size());
                }else{
                    for(int i=0;i<105;i++)app.tick();
                    assertInstanceOf(Rejected.class,result.getNow(null));
                    assertTrue(h.messages.stream().noneMatch(m->m.contains("accepted run")));
                    assertTrue(h.disk.values().stream().allMatch(row->row.status().stages().isEmpty()));
                }
            }
        }
    }
    @Test void CT05Cleanup() throws Exception {
        for(String fault:List.of("partial","dropped","uncertain")){
            var f=new FullFakes();f.waitAt=Component.Execution;
            f.dropCleanup=fault.equals("dropped");
            var effects=new Effects(fault.equals("uncertain")?Certainty.UNCERTAIN:Certainty.PARTIAL,
                1,2,List.of(UUID.randomUUID()));
            f.failure=new Failure(End.CANCELLED,Reason.CANCELLED,effects);
            var h=new ControlledHost();
            try(var app=driver(h,f)){
                var id=submit(app,h.a,"request work x");
                for(int i=0;i<8;i++)app.tick();
                assertTrue(f.polls>0);
                int before=f.polls;
                app.cancel(h.a,id);app.cancel(h.a,id);
                for(int i=0;i<26;i++)app.tick();
                assertEquals(1,f.stops);
                assertEquals(before,f.polls);
                assertEquals(id,f.cleanup.run());
                assertTrue(f.cleanup.generation()>f.contexts.getLast().generation());
                var s=app.status(h.a,id);
                if(fault.equals("partial")){
                    assertEquals(Phase.CLOSED,s.phase());
                    assertEquals(Shell.CANCELLED,s.terminal().orElseThrow().shell());
                    assertEquals(effects,s.terminal().orElseThrow().effects());
                    assertEquals(2,h.disk.get(id).revision());
                    assertEquals(1,f.cleanupPolls);
                }else{
                    assertEquals(Phase.FENCED,s.phase());
                    assertTrue(s.terminal().isEmpty());
                }
            }
        }
    }
    @Test void CT05Stale() throws Exception {
        for(boolean stale:List.of(true,false)){
            var f=new FullFakes();
            f.staleHandle=stale;f.corruptLink=!stale;f.waitAt=Component.Domain;
            var h=new ControlledHost();
            try(var app=driver(h,f)){
                var id=submit(app,h.a,"request work x");
                var status=finish(app,h.a,id);
                assertEquals(Shell.FAILED,status.terminal().orElseThrow().shell());
                assertEquals(List.of(Component.Domain),f.calls);
                assertEquals(0,f.polls);
            }
        }
    }
}
