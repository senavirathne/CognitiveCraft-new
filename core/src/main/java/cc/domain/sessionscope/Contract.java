package cc.domain.sessionscope;
import cc.contract.Types.*;

public interface Contract {
    boolean current(Context context, PrincipalSource player);
}
