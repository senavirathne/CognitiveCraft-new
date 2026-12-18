package cc.research;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Simulated extends Immediate implements Research {
    public Simulated(){super(Component.Research,Binding.SIMULATED);}
    public Step<Assessment> evaluate(Context context,Resolution input){
        return answer(context,new Assessment(new UUID(0,0),new UUID(0,0),0,false,true));
    }
}
