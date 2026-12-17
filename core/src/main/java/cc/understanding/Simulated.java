package cc.understanding;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import static cc.Composition.*;
import java.util.UUID;

public final class Simulated extends Immediate implements Understanding {
    public Simulated(){super(Component.Understanding,Binding.SIMULATED);}
    public Step<Intent> interpret(Context context,Envelope input){
        return answer(context,exampleIntent());
    }
}
