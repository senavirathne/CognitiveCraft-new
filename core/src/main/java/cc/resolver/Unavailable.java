package cc.resolver;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Unavailable extends Response implements Resolver {
    public Unavailable(){super(Component.Resolver,Binding.UNAVAILABLE);}
    public Step<Resolution> resolve(Context context,Inventory input){
        return answer(context,null);
    }
}
