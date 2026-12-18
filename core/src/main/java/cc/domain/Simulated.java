package cc.domain;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Simulated extends Immediate implements Domain {
    public Simulated(){super(Component.Domain,Binding.SIMULATED);}
    public Step<Scoped> scope(Context context,Intent input){
        return answer(context,exampleScope());
    }
}
