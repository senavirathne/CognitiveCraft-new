package cc.platform;

import cc.contract.Outcomes.*;
import cc.contract.Ports.Telemetry;
import cc.contract.Types.*;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class Recorder {
    /** Host-only diagnostics. Never serialized as a gameplay or telemetry event. */
    public enum TimeoutLimit { OPERATION_WAIT, EXECUTION_WINDOW, NO_PROGRESS, HARD_DEADLINE, CLEANUP }
    public enum TimeoutActivity {
        STARTUP_SCAN, STARTUP_CLOSE, PREPARATION, ADMISSION, ADMISSION_READBACK,
        DISPATCH, COMPONENT_WAIT, CLEANUP_WAIT, CLOSE_WRITE, CLOSE_READBACK,
        SETTLEMENT_READ, SETTLEMENT_WRITE, DAMAGED_ROW_REPAIR
    }
    public enum WorkUnit { CLOSURES, ROUTE_STAGES }
    /** Ticks use the binding's elapsed clock. Unknown remaining work or progress tick is -1.
     * Stage counts describe validated handoffs, never an effect or a durable publication. */
    public record TimeoutEvent(long sequence,TimeoutLimit limit,TimeoutActivity activity,
            Optional<Component> owner,long observedTick,long cutoffTick,long lastProgressTick,
            WorkUnit unit,int completed,int remaining,boolean outcomeUncertain){}
    public record TimeoutEvents(List<TimeoutEvent> events,long dropped){
        public TimeoutEvents{events=List.copyOf(events);}
    }
    /** Owned by a single binding on the host thread. Reading never consumes a record. */
    public static final class TimeoutBuffer {
        private static final int CAPACITY=64;
        private final Deque<TimeoutEvent> recent=new ArrayDeque<>(CAPACITY);
        private long sequence,dropped;
        public void record(TimeoutLimit limit,TimeoutActivity activity,Component owner,long tick,
                           long cutoff,long progress,WorkUnit unit,int completed,int remaining,boolean uncertain){
            if(recent.size()==CAPACITY){recent.removeFirst();dropped++;}
            recent.addLast(new TimeoutEvent(++sequence,limit,activity,Optional.ofNullable(owner),
                tick,cutoff,progress,unit,completed,remaining,uncertain));
        }
        public TimeoutEvents snapshot(){return new TimeoutEvents(List.copyOf(recent),dropped);}
    }

    public record Entry(Component owner,Binding binding,long tick,boolean preview){}
    private final ArrayBlockingQueue<Entry> entries;
    private long drops;

    private final Telemetry sink;
    private final Mode mode;
    private final Mac mac;
    private static final List<String> OPERATIONS=List.of("work","organize","teach","address","identity",
        "catalog","plan","history","share","strategy","freeText");
    private static final List<String> TERMINALS=List.of("PREVIEW_COMPLETE","UNAVAILABLE","CANCELLED","INTERRUPTED","FAILED");

    public Recorder(boolean enabled){
        entries=enabled?new ArrayBlockingQueue<>(64):null;
        sink=null;
        mode=null;
        mac=null;
    }
    public void record(Stage stage,long tick){
        if(entries!=null && !entries.offer(new Entry(stage.owner(),stage.binding(),tick,stage.previewOnly()))) drops++;
    }
    public Entry poll(){return entries==null?null:entries.poll();}
    public long drops(){return drops;}

    public Recorder(Telemetry sink,Mode mode){
        this.sink=Objects.requireNonNull(sink);
        this.mode=Objects.requireNonNull(mode);
        entries=null;
        byte[] key=sink.key();
        if(key==null || key.length!=32)throw new IllegalArgumentException("invalid telemetry key");
        try{
            mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key,"HmacSHA256"));
        }catch(GeneralSecurityException e){throw new IllegalStateException("telemetry unavailable",e);}
    }
    // Recorder and Mac stay confined to the host thread. No raw identifier reaches a sink.
    private String opaque(UUID id){
        return HexFormat.of().formatHex(mac.doFinal(id.toString().getBytes(StandardCharsets.UTF_8)));
    }
    private void emit(Event event){
        try{if(sink.offer(event))return;}
        catch(RuntimeException unavailable){}
        lost();
    }
    private void lost(){
        drops++;
        try{sink.dropped();}catch(RuntimeException unavailable){}
    }
    public Trace trace(UUID run,UUID trace){
        return new Trace(opaque(run),opaque(trace));
    }
    // The server can generate the three decisions on its existing writer.
    // Only the host observes the acknowledgement and computes opaque IDs.
    public interface RecoverySink extends Telemetry {
        boolean interrupted(Closure outcome);
    }
    public record Closure(String run,String trace,boolean simulated,Shell shell,Reason reason){
        public Decision recovery(){
            return new Decision(1,run,trace,"Lifecycle","recover",List.of("restore","interrupt"),
                "interrupt",shell.name(),1,simulated);
        }
        public Decision terminal(){
            if(shell==Shell.ANSWERED || shell==Shell.REFUSED)
                return new Decision(2,run,trace,"Lifecycle","terminal",List.of("ANSWERED","REFUSED"),
                    shell.name(),reason.name(),2,simulated);
            return new Decision(1,run,trace,"Lifecycle","terminal",TERMINALS,shell.name(),reason.name(),1,simulated);
        }
        public Decision finish(){
            return new Decision(1,run,trace,"CognitiveCraft","finish",List.of("closed","fenced"),"closed",shell.name(),1,simulated);
        }
    }
    public void recovered(Status status,boolean interrupted){
        var events=trace(status.run(),status.trace());
        var end=status.terminal().orElseThrow();
        if(!interrupted){
            events.decision("Lifecycle","recover",List.of("restore","interrupt"),"restore",end.shell().name());
            return;
        }
        var outcome=events.outcome(end);
        if(sink instanceof RecoverySink worker){
            try{if(worker.interrupted(outcome))return;}
            catch(RuntimeException unavailable){}
            for(int i=0;i<3;i++)lost();
            return;
        }
        emit(outcome.recovery());
        emit(outcome.terminal());
        emit(outcome.finish());
    }

    public final class Trace {
        private final String run,trace;
        private final boolean simulated=mode==Mode.SIMULATION;
        private Trace(String run,String trace){this.run=run;this.trace=trace;}

        private void decision(String component,String point,List<String> options,String selection,String reason){
            emit(new Decision(1,run,trace,component,point,options,selection,reason,1,simulated));
        }
        public void accepted(String operation,Form form,Host host){
            if(!OPERATIONS.contains(operation))throw new IllegalArgumentException("unknown operation");
            decision("Lifecycle","admission",List.of("accept","reject"),"accept","NONE");
            decision("CognitiveCraft","operation",OPERATIONS,operation,form.name());
            decision("Composition","modeGuard",List.of("PRODUCTION","SIMULATION"),mode.name(),host.name());
        }
        public void rejected(Reason reason){
            decision("Lifecycle","admission",List.of("accept","reject"),"reject",reason.name());
        }
        public void cancelled(Reason reason){
            decision("Lifecycle","cancel",List.of("cancel","keep"),"cancel",reason.name());
        }
        private Closure outcome(Terminal end){
            return new Closure(run,trace,simulated,end.shell(),end.reason());
        }
        public void terminal(Terminal end){
            var closed=outcome(end);
            emit(closed.terminal());
            emit(closed.finish());
        }
        public void fenced(Lifecycle.Fence cause){
            decision("CognitiveCraft","finish",List.of("closed","fenced"),"fenced",cause.name());
        }
        public void invoked(Step<?> result,long ticks,long nanos){
            Stage stage=result.stage();
            if(stage.binding()==Binding.REAL)
                emit(new Decision(2,run,trace,"Composition","binding",List.of("REAL"),"REAL",stage.owner().name(),2,false));
            else decision("Composition","binding",List.of("UNAVAILABLE","SIMULATED"),stage.binding().name(),stage.owner().name());
            String method=switch(stage.owner()){
                case Understanding -> "interpret";
                case Domain -> "scope";
                case Knowledge -> "lookup";
                case Resolver -> "resolve";
                case Research -> "evaluate";
                case Coordination -> "assign";
                case Execution -> "execute";
            };
            String outcome=switch(result){
                case Ready<?> ready -> "ready";
                case Waiting<?> waiting -> "waiting";
                case Halt<?> halt -> "halt";
            };
            emit(new Span(stage.version(),run,trace,opaque(stage.output()),opaque(stage.predecessor()),
                stage.owner(),1,stage.binding(),method,ticks,nanos/1_000_000.0,outcome,simulated,stage.previewOnly()));
        }
    }
}
