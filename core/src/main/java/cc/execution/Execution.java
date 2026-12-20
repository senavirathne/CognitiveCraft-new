package cc.execution;
import cc.contract.Types.*;
public interface Execution extends cc.contract.Continuation<Progress> {
    Step<Progress> execute(Context context, Assignment input);
}
