package cc.domain.bootstrapauthority;

import cc.contract.Tasks;
import cc.contract.Ports.Membership;
import cc.contract.Types.*;
import java.util.*;

/** Proves read eligibility only. A grant and an enrollment are independently required. */
public final class Real implements Contract {
    public Scoped authorize(Context context,PrincipalSource subject,Intent intent,Membership members,Tasks.Directory grants){
        Scope scope=context.scope();
        if(subject==null || subject.host()!=Host.SERVER || context.preview() || context.epoch()!=subject.epoch()
            || !scope.equals(cc.platform.Context.scope(subject,Mode.PRODUCTION)) || !Tasks.request(intent))
            return refuse(scope,intent,Answer.TASK_DENIED);
        if(!Tasks.parameters(intent))return refuse(scope,intent,Answer.TASK_INVALID);
        var grant=grants.lookup(scope,intent).orElse(null);
        if(grant==null || !grant.matches(scope,grant.actor(),intent))return refuse(scope,intent,Answer.TASK_DENIED);
        var roster=members.citizens(scope);
        if(roster.answer()!=Answer.CITIZENS || roster.total()!=1 ||
            !roster.villagers().getFirst().equals(grant.actor()) || !members.eligible(scope,grant.actor()))
            return refuse(scope,intent,Answer.TASK_DENIED);
        return new Scoped(intent,scope.domain(),grant.actor(),false,0,false);
    }
    private Scoped refuse(Scope scope,Intent input,Answer reason){
        return new Scoped(input,scope.domain(),null,false,0,false,Optional.of(new CommandReply(reason)));
    }
}
