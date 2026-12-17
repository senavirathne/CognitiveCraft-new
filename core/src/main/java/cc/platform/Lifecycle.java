package cc.platform;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import java.util.*;

public final class Lifecycle {
    public static final Effects NONE = new Effects(Certainty.UNTOUCHED,0,0,List.of());
    private Lifecycle(){}
    public static Status transition(UUID run,UUID trace,Phase phase,List<Stage> stages,long left,Terminal terminal){
        String text=phase.name().toLowerCase(Locale.ROOT);
        if(phase==Phase.RECONCILING)text="reconciliation pending";
        if(phase==Phase.FENCED)text="storage unavailable";
        if(terminal!=null)text=switch(terminal.shell()){
            case PREVIEW_COMPLETE -> "done (simulated)";
            case UNAVAILABLE -> "not available yet: "+terminal.owner().orElseThrow();
            case REAL_COMPLETE -> throw new IllegalStateException("unproved effect");
            default -> terminal.shell().name().toLowerCase(Locale.ROOT);
        };
        var message=new StringBuilder(text).append(" run ").append(run).append(" trace=").append(trace);
        for(Stage s:stages)message.append(" ").append(s.owner()).append("[").append(s.binding()).append("]")
            .append(s.previewOnly()?"(PREVIEW_ONLY)":"");
        message.append(" remaining=").append(Math.max(left,0));
        return new Status(run,trace,phase,stages,Math.max(0,left),Optional.ofNullable(terminal),message.toString());
    }
    public static Terminal end(Shell shell,Reason reason,List<Stage> stages){
        Stage last=stages.isEmpty()?null:stages.getLast();
        return new Terminal(shell,Optional.empty(),Optional.ofNullable(reason).orElse(Reason.NONE),
            Optional.ofNullable(last==null?null:last.owner()),last==null?Binding.REAL:last.binding(),NONE);
    }
}
