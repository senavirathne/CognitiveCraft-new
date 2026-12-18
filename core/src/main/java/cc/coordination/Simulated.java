package cc.coordination;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Simulated extends Immediate implements Coordination {
    public Simulated(){super(Component.Coordination,Binding.SIMULATED);}
    public Step<Assignment> assign(Context context,Resolution input){
        return answer(context,assignment());
    }
}
