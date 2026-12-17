package cc.understanding;
import cc.contract.Types.*;
public interface Understanding extends cc.contract.Continuation {
    Step<Intent> interpret(Context context, Envelope input);
}
