package cc.knowledge.inventoryfence;
import cc.contract.Lookup.*;
import cc.contract.Types.Context;
import cc.contract.Outcomes.Reason;
import java.util.*;

public final class Real implements Contract {
    private final cc.knowledge.compatibilitycheck.Real compatibility=new cc.knowledge.compatibilitycheck.Real();
    public View inspect(Context context, Request request, Page page, long currentRevision){
        return inspect(context,request,page,currentRevision,1);
    }
    public View inspect(Context context,Request request,Page page,long currentRevision,int runtime){
        Reason fault=page.fault();
        if(!request.key().equals(page.key()))fault=Reason.AUTHORITY_DENIED;
        else if(fault==Reason.NONE && page.revision()!=currentRevision)fault=Reason.STALE_OBSERVATION;
        else if(fault==Reason.NONE && page.expected()!=page.roots().size())fault=Reason.STORAGE_UNAVAILABLE;
        if(fault!=Reason.NONE)return new View(request,context,page.revision(),fault,List.of());
        var candidates=new TreeMap<String,Candidate>();
        var decisions=new HashSet<UUID>();
        for(var entry:page.roots()){
            if(!entry.body().capability().equals(request.key().capability()) ||
                !entry.equals(page.bodies().get(entry.hash())) || entry.revision()>page.revision() ||
                !decisions.add(entry.decision()) || candidates.containsKey(entry.hash()))
                return new View(request,context,page.revision(),Reason.ARTIFACT_INVALID,List.of());
            candidates.put(entry.hash(),compatibility.check(entry,page,runtime));
        }
        return new View(request,context,page.revision(),Reason.NONE,List.copyOf(candidates.values()));
    }
}
