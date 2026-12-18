package cc.research;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Unavailable extends Immediate implements Research {
    public Unavailable(){super(Component.Research,Binding.UNAVAILABLE);}
    public Step<Assessment> evaluate(Context context,Resolution input){
        return answer(context,null);
    }
}
