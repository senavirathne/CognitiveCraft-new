package cc.domain.bootstrapauthority;

import cc.contract.Types.*;
import cc.contract.Ports.Membership;
import cc.contract.Tasks.Directory;

public interface Contract {
    Scoped authorize(Context context,PrincipalSource subject,Intent intent,Membership members,Directory grants);
}
