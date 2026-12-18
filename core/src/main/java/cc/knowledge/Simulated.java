package cc.knowledge;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Simulated extends Immediate implements Knowledge {
    public Simulated(){super(Component.Knowledge,Binding.SIMULATED);}
    public Step<Inventory> lookup(Context context,Scoped input){
        return answer(context,exampleInventory());
    }
    public Step<Publication> publish(Context context,Assessment assessment){return answer(context,new Publication(new UUID(0,0),0,true));}
}
