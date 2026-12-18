package cc.domain;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Unavailable extends Immediate implements Domain {
    public Unavailable(){super(Component.Domain,Binding.UNAVAILABLE);}
    public Step<Scoped> scope(Context context,Intent input){
        return answer(context,null);
    }
}
