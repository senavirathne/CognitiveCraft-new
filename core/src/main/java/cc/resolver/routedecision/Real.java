package cc.resolver.routedecision;
import cc.contract.Lookup.*;
import cc.contract.Outcomes.Reason;
import cc.contract.Outcomes.Route;
import java.util.*;

public final class Real implements Contract {
    private Decision stop(Input input,Route route,Reason reason){
        return new Decision(input,route,reason,Optional.empty());
    }
    public Decision decide(Input input,Reason limit,Optional<Candidate> choice){
        if(limit!=Reason.NONE){
            var route=switch(limit){
                case AUTHORITY_DENIED -> Route.UNAUTHORIZED;
                case UNSUPPORTED_PRIMITIVE,UNSUPPORTED_RUNTIME -> Route.UNSUPPORTED_RUNTIME;
                default -> Route.BLOCKED;
            };
            return stop(input,route,limit);
        }
        if(choice.isPresent())return new Decision(input,Route.RESOLVED,Reason.NONE,choice);
        var reasons=EnumSet.noneOf(Reason.class);
        for(var c:input.view().candidates())reasons.add(c.reason());
        if(reasons.contains(Reason.RESOURCE_MISSING))return stop(input,Route.BLOCKED,Reason.RESOURCE_MISSING);
        if(reasons.contains(Reason.KNOWLEDGE_REQUIRED))return stop(input,Route.BLOCKED,Reason.KNOWLEDGE_REQUIRED);
        if(reasons.contains(Reason.AUTHORITY_DENIED))return stop(input,Route.UNAUTHORIZED,Reason.AUTHORITY_DENIED);
        if(reasons.contains(Reason.DEPENDENCY_INCOMPATIBLE))
            return stop(input,Route.INCOMPATIBLE,Reason.DEPENDENCY_INCOMPATIBLE);
        if(reasons.contains(Reason.ARTIFACT_QUARANTINED))
            return stop(input,Route.BLOCKED,Reason.ARTIFACT_QUARANTINED);
        if(!reasons.isEmpty())return stop(input,Route.BLOCKED,Reason.ARTIFACT_INVALID);
        return stop(input,input.support()==Support.BROAD?Route.NEEDS_PLANNING:Route.MISSING_IMPLEMENTATION,
            Reason.KNOWLEDGE_REQUIRED);
    }
}
