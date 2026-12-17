package cc.coordination;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Unavailable extends Immediate implements Coordination {
    public Unavailable(){super(Component.Coordination,Binding.UNAVAILABLE);}
    public Step<Assignment> assign(Context context,Resolution input){
        return answer(context,null);
    }
}
