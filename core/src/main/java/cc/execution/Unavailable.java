package cc.execution;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Unavailable extends Immediate implements Execution {
    public Unavailable(){super(Component.Execution,Binding.UNAVAILABLE);}
    public Step<Progress> execute(Context context,Assignment input){
        return answer(context,null);
    }
}
