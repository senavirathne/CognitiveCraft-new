package cc.fixtures;
import java.util.*;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;

public final class FullFakes {
    public static void verify(List<String> wanted,List<Stage> stages,Binding binding){
        if(stages.size()!=wanted.size())throw new IllegalArgumentException("size");
        Set<UUID> links=new HashSet<>();
        for(int i=0;i<wanted.size();i++){
            Stage s=stages.get(i);
            if(!s.owner().name().equals(wanted.get(i)) || s.binding()!=binding || !links.add(s.output())
                || s.sequence()!=i+1 || s.version()!=1 || s.predecessor()==null
                || i>0 && !s.predecessor().equals(stages.get(i-1).output()))throw new IllegalArgumentException("chain");
            String edge=i==0?"":wanted.get(i-1)+"/"+wanted.get(i);
            boolean preview=Set.of("Resolver/Research","Research/Execution","Research/Coordination","Knowledge/Coordination").contains(edge);
            if(s.previewOnly()!=preview)throw new IllegalArgumentException("preview");
        }
    }
    public static Step<?> halt(Outcome outcome,Stage stage){
        return new Halt<>(new Failure(outcome,Reason.ACTION_FAILED,new Effects(Certainty.UNCERTAIN,0,1,List.of())),stage);
    }
}
