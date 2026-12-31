package cc.resolver.candidatefacts;
import cc.contract.Lookup;
import cc.contract.Lookup.*;
import cc.contract.Tasks;
import cc.contract.Types.Context;
import cc.contract.Outcomes.Reason;

public final class Real implements Contract {
    public Reason assess(Context now,Input input){
        var view=input.view();
        var first=view.request().authorized();
        if(!input.authorized() || view.fault()==Reason.AUTHORITY_DENIED)return Reason.AUTHORITY_DENIED;
        if(!Lookup.sameRun(now,view.context(),3,input.knowledge().output()) ||
           input.currentRevision()!=view.revision())return Reason.STALE_OBSERVATION;
        if(view.fault()!=Reason.NONE)return view.fault();
        var observed=input.observation().orElse(null);
        if(observed==null)return Reason.STALE_OBSERVATION;
        var read=observed.request();
        if(!read.subject().equals(first.subject()) || !read.grant().equals(first.grant()) ||
            !read.intent().equals(first.intent()) || read.context().tick()!=now.tick() ||
            !Lookup.sameRun(read.context(),first.context(),1,first.context().predecessor()))
            return Reason.STALE_OBSERVATION;
        if(observed instanceof Tasks.Blocked blocked)return switch(blocked.blocker()){
            case ACCESS -> Reason.AUTHORITY_DENIED;
            case ACTOR -> Reason.ACTOR_UNAVAILABLE;
            case TARGET -> Reason.TARGET_UNAVAILABLE;
            case REACH -> Reason.TARGET_INVALID;
        };
        if(observed instanceof Tasks.Clearance clearance){
            if(input.support()!=Support.DIRECT)return Reason.UNSUPPORTED_PRIMITIVE;
            if(read.quantity()==1)return Reason.NONE;
            if(read.quantity()==2 && "teach".equals(read.intent().operation()) &&
                clearance.policy().proposal().filter(program->program.repeatsDelivery() &&
                    program.acceptsQuantity(read)).isPresent())return Reason.NONE;
            return Reason.UNSUPPORTED_PRIMITIVE;
        }
        var facts=(Tasks.Facts)observed;
        if(facts.mature()<read.quantity())return Reason.RESOURCE_MISSING;
        if(facts.space()<read.quantity() || facts.carrying()<1)return Reason.STORAGE_LIMIT_REACHED;
        return switch(input.support()){
            case ABSENT -> Reason.UNSUPPORTED_PRIMITIVE;
            case UNKNOWN -> Reason.KNOWLEDGE_REQUIRED;
            case DIRECT,BROAD -> Reason.NONE;
        };
    }
}
