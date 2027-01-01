package cc.resolver;

import cc.contract.Types.*;
import cc.contract.Lookup;
import cc.contract.Outcomes.Reason;
import cc.contract.Outcomes.Route;
import java.util.List;
import java.util.Optional;

public final class Real extends cc.Composition.Immediate implements Resolver.V2 {
    public static final class Inspection extends cc.Preview.Parent {
        public Inspection(Mode mode) { super(Component.Resolver, mode); }
        protected Step<Resolution> inspect(Context now, Object input, Intent original) {
            return resolve(now, (Inventory) input, original);
        }
        private Step<Resolution> resolve(Context now, Inventory view, Intent original) {
            var intent = cc.Preview.check(now, view, original);
            var op = intent.operation();
            boolean addressed = op.equals("address") || op.equals("strategy");
            cc.Preview.require(!now.preview() && now.sequence() == (addressed ? 4 : 3)
                && "dry:selection".equals(view.support()) && view.complete()
                && intent.purpose() == Action.REQUEST);
            // No pin or dispatch authority. Only a review request may hypothesize a missing method.
            boolean review = switch (op) {
                case "teach", "plan", "strategy" -> true;
                case "work", "organize", "address" -> false;
                default -> throw new IllegalArgumentException("unsupported selection");
            };
            return answer(now, new Resolution(view, review ? Route.MISSING_IMPLEMENTATION : Route.NEEDS_PLANNING,
                review ? List.of(Reason.KNOWLEDGE_REQUIRED) : List.of(), Optional.empty(), 0, true));
        }
    }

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
