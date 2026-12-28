package cc.domain.actorenrollment;
import cc.contract.Types.*;
import cc.contract.Ports.*;
import java.util.List;

public final class Real implements Contract {
    private final EntityAccess world;
    private final Membership members;
    public Real(EntityAccess world,Membership members){
        this.world=world;
        this.members=members;
    }
    public CommandReply select(Scope scope,PrincipalSource player,Enrollment target){
        var actor=target.villager();
        if(world==null || player.host()!=Host.SERVER ||
                !scope.equals(cc.platform.Context.scope(player,Mode.PRODUCTION)) ||
                !world.canEnroll(player,actor) || !members.eligible(scope,actor))
            return new CommandReply(Answer.ENROLLMENT_UNAVAILABLE);
        // Only the serialized settlement can make this proposal visible.
        return new CommandReply(Answer.ENROLLED,List.of(actor),1);
    }
}
