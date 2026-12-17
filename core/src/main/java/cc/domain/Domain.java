package cc.domain;
import cc.contract.Types.*;
public interface Domain extends cc.contract.Continuation {
    Step<Scoped> scope(Context context, Intent input);
}
