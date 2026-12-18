package cc.resolver;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Simulated extends Response implements Resolver {
    public Simulated(){super(Component.Resolver,Binding.SIMULATED);}
    public Step<Resolution> resolve(Context context,Inventory input){
        return answer(context,resolution(Route.RESOLVED));
    }
}
