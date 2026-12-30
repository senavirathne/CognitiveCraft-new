package cc.coordination.directassignment;

import cc.contract.Cells.*;
import cc.contract.Types.*;
import cc.contract.Lookup;
import java.util.*;

/** Server-thread ownership. A lease can only be used or released by its exact holder. */
public final class Real implements Contract {
    private final Map<UUID,Claim> active=new HashMap<>();
    public Optional<Claim> claim(Plan plan,Context now){
        var request=plan.request();
        if(!Lookup.sameRun(now,request.authorized().context(),4,now.predecessor()))return Optional.empty();
        var candidate=new Claim(plan,now);
        return active.putIfAbsent(request.key().actor(),candidate)==null?Optional.of(candidate):Optional.empty();
    }
    public boolean held(Claim claim){
        return active.get(claim.plan().request().key().actor())==claim;
    }
    public boolean release(Claim claim){
        return held(claim) && active.remove(claim.plan().request().key().actor())==claim;
    }
}
