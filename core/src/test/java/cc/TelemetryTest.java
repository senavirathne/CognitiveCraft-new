package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TelemetryTest {

    @Test void CT11(){
        var h=new ControlledHost();
        String canary=UUID.randomUUID().toString();
        try(var app=open(h,Mode.PRODUCTION,1)){
            finish(app,h.a,submit(app,h.a,"ask "+canary));
            assertFalse(h.disk.toString().contains(canary));
            assertFalse(h.messages.toString().contains(canary));
        }
    }
    @Test void CT11Overflow() throws Exception {
        type();
        Class<?> recorder=Class.forName("cc.platform.Recorder");
        var record=recorder.getMethod("record",Stage.class,long.class);
        var poll=recorder.getMethod("poll");
        for(boolean enabled:List.of(false,true)){
            var instance=recorder.getConstructor(boolean.class).newInstance(enabled);
            var canary=UUID.randomUUID();
            var stage=new Stage(Component.Domain,Binding.SIMULATED,1,"preview",canary,canary,canary,1,1,false);
            for(long i=0;i<70;i++)record.invoke(instance,stage,i);
            assertEquals(enabled?6L:0L,recorder.getMethod("drops").invoke(instance));
            int count=0;
            for(Object entry;(entry=poll.invoke(instance))!=null;count++)
                assertFalse(entry.toString().contains(canary.toString()));
            assertEquals(enabled?64:0,count);
        }
    }
    private List<String> replay(long seed){
        var random=new Random(seed);
        var h=new ControlledHost();
        List<String> projection=new ArrayList<>();
        try(var app=open(h,Mode.SIMULATION,1)){
            for(int i=0;i<16;i++){
                var id=submit(app,h.a,random.nextBoolean()?"ask question":"request work opaque");
                var status=finish(app,h.a,id);
                projection.add(status.stages().stream().map(s->s.owner()+"/"+s.ticks()).toList().toString());
            }
        }
        return projection;
    }
    @Test void CT11Replay(){
        assertEquals(replay(17),replay(17));
        assertNotEquals(replay(17),replay(18));
    }
}
