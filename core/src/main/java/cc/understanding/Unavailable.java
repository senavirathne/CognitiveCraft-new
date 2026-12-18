package cc.understanding;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Unavailable extends Immediate implements Understanding {
    public Unavailable(){super(Component.Understanding,Binding.UNAVAILABLE);}
    public Step<Intent> interpret(Context context,Envelope input){
        return answer(context,null);
    }
}
