package cc;
import cc.contract.Types.*;
import cc.contract.Ports.*;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
    private static final List<String> OPERATIONS=List.of("work","organize","teach","address","identity",
        "catalog","plan","history","share","strategy","freeText");
    private static final List<String> TERMINALS=List.of("PREVIEW_COMPLETE","UNAVAILABLE","CANCELLED","INTERRUPTED","FAILED");
    private static final Map<Component,String> METHODS=Map.of(Component.Understanding,"interpret",Component.Domain,"scope",
        Component.Knowledge,"lookup",Component.Resolver,"resolve",Component.Research,"evaluate",
        Component.Coordination,"assign",Component.Execution,"execute");

    private static class Capture implements Telemetry {
        final byte[] secret=new byte[32];
        final List<Event> events=new ArrayList<>();
        int drops,offers,capacity=Integer.MAX_VALUE;
        boolean broken;
        Capture(){new Random(17).nextBytes(secret);}
        public byte[] key(){return secret.clone();}
        public boolean offer(Event e){
            offers++;
            if(broken)throw new IllegalStateException();
            return events.size()<capacity && events.add(e);
        }
        public void dropped(){drops++;}
        String hash(UUID id){
            try{
                Mac mac=Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret,"HmacSHA256"));
                return HexFormat.of().formatHex(mac.doFinal(id.toString().getBytes(StandardCharsets.UTF_8)));
            }catch(java.security.GeneralSecurityException e){throw new AssertionError(e);}
        }
        List<Decision> decisions(String point){
            return events.stream().filter(Decision.class::isInstance).map(Decision.class::cast)
                .filter(d->d.point().equals(point)).toList();
        }
        List<Span> spans(){
            return events.stream().filter(Span.class::isInstance).map(Span.class::cast).toList();
        }
        void check(String point,String component,List<String> options,String selected,String reason){
            var matches=decisions(point);
            assertEquals(1,matches.size(),point);
            Decision d=matches.getFirst();
            assertEquals(1,d.ruleVersion());
            assertEquals(component,d.component());
            assertEquals(options,d.options());
            assertThrows(UnsupportedOperationException.class,()->d.options().add("other"));
            assertEquals(selected,d.selection());
            assertEquals(reason,d.reason());
        }
        void joined(Status status,Mode mode){
            assertFalse(events.isEmpty());
            for(Event e:events){
                assertEquals(1,e.version());
                assertEquals(hash(status.run()),e.run());
                assertEquals(hash(status.trace()),e.trace());
                assertEquals(mode==Mode.SIMULATION,e.simulated());
            }
            assertEquals(0,drops);
        }
    }

    private static void schema(Capture t,Status status,Mode mode,String op,String form){
        t.joined(status,mode);
        t.check("operation","CognitiveCraft",OPERATIONS,op,form);
        t.check("modeGuard","Composition",List.of("PRODUCTION","SIMULATION"),mode.name(),"DRIVER");
        t.check("admission","Lifecycle",List.of("accept","reject"),"accept","NONE");
        var end=status.terminal().orElseThrow();
        t.check("terminal","Lifecycle",TERMINALS,end.shell().name(),end.reason().name());
        t.check("finish","CognitiveCraft",List.of("closed","fenced"),"closed",end.shell().name());
        var bindings=t.decisions("binding");
        var stages=status.stages();
        assertEquals(5+2*stages.size(),t.events.size());
        assertEquals(stages.size(),bindings.size());
        assertEquals(stages.size(),t.spans().size());
        double measured=0;
        for(int i=0;i<stages.size();i++){
            Stage s=stages.get(i);
            Span span=t.spans().get(i);
            assertEquals(t.hash(s.output()),span.span());
            assertEquals(t.hash(s.predecessor()),span.parent());
            assertEquals(i==0?span.trace():t.spans().get(i-1).span(),span.parent());
            assertEquals(s.owner(),span.component());
            assertEquals(METHODS.get(s.owner()),span.choice());
            assertEquals(1,span.depth());
            assertEquals(s.binding(),span.binding());
            assertEquals(s.previewOnly(),span.previewOnly());
            assertEquals(0,span.ticks());
            assertTrue(Double.isFinite(span.millis()) && span.millis()>=0);
            measured+=span.millis();
            assertEquals(mode==Mode.SIMULATION?"ready":"halt",span.outcome());
            assertEquals(new Decision(1,span.run(),span.trace(),"Composition","binding",
                List.of("UNAVAILABLE","SIMULATED"),s.binding().name(),s.owner().name(),1,span.simulated()),bindings.get(i));
        }
        assertTrue(measured>0);
    }
    @Test void CT11Schema(){
        for(Mode mode:Mode.values()){
            var h=new ControlledHost();
            var t=new Capture();
            try(var app=open(h,mode,1,t)){
                for(String op:OPERATIONS){
                    t.events.clear();
                    var id=submit(app,h.a,op.equals("freeText")?"ask hello":"request "+op+" test");
                    schema(t,finish(app,h.a,id),mode,op,"COMMAND");
                }
                t.events.clear();
                var input=app.submit(h.a,new Envelope(Form.CHAT,"@cc hello")).toCompletableFuture();
                app.tick();
                var id=assertInstanceOf(Accepted.class,input.getNow(null)).run();
                schema(t,finish(app,h.a,id),mode,"freeText","CHAT");
            }
        }
    }
    @Test void CT11Private() throws Exception {
        for(boolean enabled:List.of(true,false)){
            var h=new ControlledHost();
            var t=new Capture();
            String canary=UUID.randomUUID().toString();
            var stdout=System.out;
            var stderr=System.err;
            var log=new java.io.ByteArrayOutputStream();
            try(var capture=new java.io.PrintStream(log)){
                System.setOut(capture);System.setErr(capture);
                try(var app=enabled?open(h,Mode.PRODUCTION,1,t):open(h,Mode.PRODUCTION,1)){
                    var id=submit(app,h.a,"ask "+canary);
                    var status=finish(app,h.a,id);
                    if(enabled)t.joined(status,Mode.PRODUCTION);
                    else {
                        for(var field:app.getClass().getDeclaredFields()){
                            if(field.getType().getName().equals("cc.platform.Recorder") ||
                                Telemetry.class.isAssignableFrom(field.getType())){
                                field.setAccessible(true);
                                assertNull(field.get(app),"active instrumentation without a binding");
                            }
                        }
                    }
                    for(Object raw:List.of(h.world,h.a.principal(),id,status.trace(),canary,status.stages().getFirst().output()))
                        assertFalse(t.events.toString().contains(raw.toString()));
                    for(String hidden:List.of(canary,t.hash(id),t.hash(status.trace()),HexFormat.of().formatHex(t.secret))){
                        assertFalse(h.messages.toString().contains(hidden));
                        assertFalse(h.disk.toString().contains(hidden));
                    }
                }
            }finally{System.setOut(stdout);System.setErr(stderr);}
            assertEquals(0,log.size());
        }
    }
    @Test void CT11Recovery(){
        var h=new ControlledHost();
        var first=new Capture();
        UUID id;
        try(var app=open(h,Mode.SIMULATION,1,first)){
            id=submit(app,h.a,"request work key");
        }
        var next=new Capture();
        h.pause=true;
        try(var app=open(h,Mode.SIMULATION,1,next)){
            assertFalse(app.ready());
            assertTrue(next.events.isEmpty());
            h.pause=false;
            h.pending.complete(h.ack);
            app.tick();
            assertTrue(app.ready());
            var status=app.status(h.a,id);
            assertEquals(Shell.INTERRUPTED,status.terminal().orElseThrow().shell());
            next.joined(status,Mode.SIMULATION);
            next.check("recover","Lifecycle",List.of("restore","interrupt"),"interrupt","INTERRUPTED");
            assertEquals(first.events.getFirst().run(),next.events.getFirst().run());
            assertTrue(next.spans().isEmpty());
            assertTrue(next.decisions("operation").isEmpty());
            assertTrue(next.decisions("binding").isEmpty());
            next.check("terminal","Lifecycle",TERMINALS,"INTERRUPTED","INTERRUPTED");
            next.check("finish","CognitiveCraft",List.of("closed","fenced"),"closed","INTERRUPTED");
            assertEquals(3,next.events.size());
        }
        var rotated=new Capture();rotated.secret[4]++;
        try(var app=open(h,Mode.SIMULATION,1,rotated)){
            rotated.joined(app.status(h.a,id),Mode.SIMULATION);
            rotated.check("recover","Lifecycle",List.of("restore","interrupt"),"restore","INTERRUPTED");
            assertEquals(1,rotated.events.size());
            assertNotEquals(first.events.getFirst().run(),rotated.events.getFirst().run());
            assertNotEquals(first.events.getFirst().trace(),rotated.events.getFirst().trace());
        }
    }
    @Test void CT11Durability(){
        var h=new ControlledHost();
        var t=new Capture();
        try(var app=open(h,Mode.PRODUCTION,1,t)){
            h.pause=true;
            var future=app.submit(h.a,cmd("ask hello")).toCompletableFuture();
            app.tick();
            assertTrue(t.decisions("admission").isEmpty());
            h.pending.complete(h.ack);
            app.tick();
            var id=assertInstanceOf(Accepted.class,future.getNow(null)).run();
            app.tick();app.tick();
            assertTrue(t.decisions("terminal").isEmpty());
            assertTrue(t.decisions("finish").isEmpty());
            h.pending.complete(h.ack);
            schema(t,finish(app,h.a,id),Mode.PRODUCTION,"freeText","COMMAND");
        }
    }
    @Test void CT11Cancel(){
        var h=new ControlledHost();
        var t=new Capture();
        try(var app=open(h,Mode.SIMULATION,2,t)){
            var id=submit(app,h.a,"request strategy test");
            int before=t.events.size();
            assertNull(app.cancel(h.b,id).run());
            UUID trace=app.status(h.a,id).trace();
            String foreign=t.events.subList(before,t.events.size()).toString();
            for(String hidden:List.of(id.toString(),trace.toString(),t.hash(id),t.hash(trace)))
                assertFalse(foreign.contains(hidden));
            t.events.clear();
            app.cancel(h.a,id);
            var status=finish(app,h.a,id);
            t.joined(status,Mode.SIMULATION);
            t.check("cancel","Lifecycle",List.of("cancel","keep"),"cancel","CANCELLED");
            t.check("terminal","Lifecycle",TERMINALS,"CANCELLED","CANCELLED");
            assertTrue(t.spans().isEmpty());
        }
    }
    @Test void CT11Refusal(){
        var h=new ControlledHost();
        var t=new Capture();
        try(var app=open(h,Mode.PRODUCTION,1,t)){
            Set<String> unique=new HashSet<>();
            for(Reason reason:List.of(Reason.REQUEST_INVALID,Reason.REQUEST_INVALID,
                    Reason.AUTHORITY_DENIED,Reason.STORAGE_UNAVAILABLE,Reason.STORAGE_UNAVAILABLE)){
                t.events.clear();
                h.fail=reason==Reason.STORAGE_UNAVAILABLE;
                var f=app.submit(reason==Reason.AUTHORITY_DENIED?h.person():h.a,
                    cmd(reason==Reason.REQUEST_INVALID?"bad":"ask hello")).toCompletableFuture();
                app.tick();
                assertEquals(new Rejected(reason),f.getNow(null));
                t.check("admission","Lifecycle",List.of("accept","reject"),"reject",reason.name());
                assertEquals(1,t.events.size());
                Event rejection=t.events.getFirst();
                assertEquals(1,rejection.version());
                for(String key:List.of(rejection.run(),rejection.trace())){
                    assertTrue(key.matches("[0-9a-f]{64}"));
                    assertTrue(unique.add(key));
                }
                assertFalse(rejection.simulated());
            }
        }
    }
    @Test void CT11Guard() throws Exception {
        var h=new ControlledHost();
        var method=type().getMethod("bind",UUID.class,Host.class,Mode.class,int.class,Player.class,Storage.class,Telemetry.class);
        var fake=new Capture(){public byte[] key(){throw new AssertionError("used before guard");}};
        for(Mode mode:Mode.values()){
            var ex=assertThrows(InvocationTargetException.class,()->method.invoke(null,h.world,Host.SERVER,mode,1,h,h,fake));
            assertInstanceOf(IllegalArgumentException.class,ex.getCause());
            var weak=new Capture(){public byte[] key(){return new byte[8];}};
            assertThrows(IllegalArgumentException.class,()->open(h,mode,1,weak));
        }
    }
    @Test void CT11Backpressure(){
        for(boolean broken:List.of(false,true)){
            var h=new ControlledHost();
            var t=new Capture();t.capacity=64;t.broken=broken;
            try(var app=open(h,Mode.SIMULATION,1,t)){
                for(int i=0;i<8;i++){
                    var status=finish(app,h.a,submit(app,h.a,"request strategy test"));
                    assertEquals(Shell.PREVIEW_COMPLETE,status.terminal().orElseThrow().shell());
                }
                assertEquals(8*19,t.offers);
                assertEquals(broken?0:64,t.events.size());
                assertEquals(t.offers-t.events.size(),t.drops);
            }
        }
    }
    private List<String> replay(long seed){
        var random=new Random(seed);
        var h=new ControlledHost();
        var t=new Capture();
        List<String> projection=new ArrayList<>();
        try(var app=open(h,Mode.SIMULATION,1,t)){
            for(int i=0;i<16;i++){
                t.events.clear();
                var id=submit(app,h.a,random.nextBoolean()?"ask question":"request work opaque");
                var status=finish(app,h.a,id);
                projection.add(status.stages().stream().map(s->s.owner()+"/"+s.ticks()).toList().toString());
                for(Event e:t.events)projection.add(switch(e){
                    case Span s -> s.component()+"/"+s.binding()+"/"+s.choice()+"/"+s.ticks()+"/"+s.outcome();
                    case Decision d -> d.component()+"/"+d.point()+"/"+d.selection()+"/"+d.reason();
                });
            }
        }
        return projection;
    }
    @Test void CT11Replay(){
        assertEquals(replay(17),replay(17));
        assertNotEquals(replay(17),replay(18));
    }
    @Test void CT11Overhead() throws Exception {
        long[] nanos=new long[2];
        int ticks=0;
        for(int batch=0;batch<6;batch++){
            List<String> baseline=null;
            for(int side=0;side<2;side++){
                int on=(side+batch)%2;
                var h=new ControlledHost();
                var t=new Capture();
                List<String> projection=new ArrayList<>();
                try(var app=on==1?open(h,Mode.SIMULATION,1,t):open(h,Mode.SIMULATION,1)){
                    for(int i=0;i<80;i++){
                        t.events.clear();
                        long start=System.nanoTime();
                        var f=app.submit(h.a,cmd("request strategy key")).toCompletableFuture();
                        for(int j=0;j<9;j++)app.tick();
                        long elapsed=System.nanoTime()-start;
                        var id=assertInstanceOf(Accepted.class,f.getNow(null)).run();
                        var status=app.status(h.a,id);
                        assertEquals(Shell.PREVIEW_COMPLETE,status.terminal().orElseThrow().shell());
                        assertEquals(on*19,t.events.size());
                        projection.add(status.stages().stream().map(s->s.owner()+"/"+s.ticks()).toList().toString());
                        if(batch>0){nanos[on]+=elapsed;if(on==1)ticks+=9;}
                    }
                }
                if(baseline==null)baseline=projection;else assertEquals(baseline,projection);
            }
        }
        assertEquals(3600,ticks);
        assertTrue(nanos[1]-nanos[0]<ticks*1_000_000L);
        Files.createDirectories(Path.of("build"));
        Files.writeString(Path.of("build/telemetry-cost.json"),
            String.format(Locale.ROOT,"{\"ticks\":%d,\"off_ns\":%d,\"on_ns\":%d}",ticks,nanos[0],nanos[1]));
    }
}
