package cc.resolver;

import cc.contract.Types.*;
import cc.contract.Lookup;
import cc.contract.Outcomes.Reason;

public final class Real extends cc.Composition.Immediate implements Resolver.V2 {
    private final cc.resolver.candidatefacts.Contract facts=new cc.resolver.candidatefacts.Real();
    private final cc.resolver.pinchoice.Contract pins=new cc.resolver.pinchoice.Real();
    private final cc.resolver.routedecision.Contract routes=new cc.resolver.routedecision.Real();
    public Real(){super(Component.Resolver,Binding.REAL);}
    public Step<Resolution> resolve(Context context,Inventory metadata){
        throw new IllegalArgumentException("task evidence required");
    }
    public Step<Lookup.Decision> resolve(Context context,Lookup.Input input){
        var reason=facts.assess(context,input);
        var choice=reason==Reason.NONE?pins.select(input.view().candidates()):java.util.Optional.<Lookup.Candidate>empty();
        return answer(context,routes.decide(input,reason,choice));
    }
}
