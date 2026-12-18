package cc.execution;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Simulated extends Immediate implements Execution {
    public Simulated(){super(Component.Execution,Binding.SIMULATED);}
    public Step<Progress> execute(Context context,Assignment input){
        return answer(context,new Progress(0,0,Phase.ACTIVE,cc.platform.Lifecycle.NONE,0,Reason.NONE,true));
    }
}
