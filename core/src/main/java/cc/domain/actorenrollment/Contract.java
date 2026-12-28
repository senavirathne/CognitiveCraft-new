package cc.domain.actorenrollment;
import cc.contract.Types.*;

public interface Contract {
    CommandReply select(Scope scope, PrincipalSource player, Enrollment target);
}
