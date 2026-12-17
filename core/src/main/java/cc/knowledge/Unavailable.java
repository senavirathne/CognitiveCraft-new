package cc.knowledge;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Unavailable extends Immediate implements Knowledge {
    public Unavailable(){super(Component.Knowledge,Binding.UNAVAILABLE);}
    public Step<Inventory> lookup(Context context,Scoped input){
        return answer(context,null);
    }
    public Step<Publication> publish(Context context,Assessment assessment){return answer(context,null);}
}
